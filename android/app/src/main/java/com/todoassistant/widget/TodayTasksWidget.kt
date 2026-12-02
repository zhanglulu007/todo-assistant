package com.todoassistant.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextDecoration
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.TodayWidgetSnapshot
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.TriggerType
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.hyperos.HyperIslandSupport
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * v1.1 Glance 1.2 Today Tasks Widget (`01-系统集成界面设计.md` §8, W-01).
 * - Uses iOS semantic light/dark colors (`TodoGlanceColors`, D7).
 * - Collects live `observeTodayWidgetSnapshot` inside `provideContent` (fixes W-01 root cause A).
 * - Responsive across 2×2 / 4×2 / 4×3 / 4×4 breakpoints.
 * - Uses `AndroidRemoteViews` Chronometer for live ticking timer rows.
 * - Supports optimistic checkmark completion with automatic rollback on failure.
 */
class TodayTasksWidget : GlanceAppWidget() {

    override val stateDefinition = PreferencesGlanceStateDefinition

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(SIZE_2X2, SIZE_4X2, SIZE_4X3, SIZE_4X4),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val userUnlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!userUnlocked) {
            provideContent {
                GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                    LockedWidgetPlaceholder()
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
        val zoneId = ZoneId.systemDefault()

        // P1-2: Preload initial snapshot & prefs before provideContent so widget sessions never
        // flash blank LoadingWidgetPlaceholder during updates or actions.
        val initialDay = LocalDate.now(zoneId)
        val initialSnapshot = runCatching { repo.observeTodayWidgetSnapshot(zoneId, initialDay).first() }.getOrNull()
        val initialShowCompleted = runCatching { prefsRepo.todayWidgetShowCompletedFlow.first() }.getOrDefault(false)
        val initialShowInbox = runCatching { prefsRepo.todayWidgetShowInboxFlow.first() }.getOrDefault(false)

        provideContent {
            val refreshTickMs by widgetUpdater.refreshTickFlow.collectAsState()
            val tickNowMs = refreshTickMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            val currentDay = Instant.ofEpochMilli(tickNowMs).atZone(zoneId).toLocalDate()
            val snapshotFlow = remember(zoneId, currentDay) {
                repo.observeTodayWidgetSnapshot(zoneId, currentDay)
            }
            val showCompletedFlow = remember { prefsRepo.todayWidgetShowCompletedFlow }
            val showInboxFlow = remember { prefsRepo.todayWidgetShowInboxFlow }

            val snapshot by snapshotFlow.collectAsState(initial = initialSnapshot)
            val showCompleted by showCompletedFlow.collectAsState(initial = initialShowCompleted)
            val showInbox by showInboxFlow.collectAsState(initial = initialShowInbox)
            val widgetPrefs = currentState<Preferences>()
            val pendingDoneIds = widgetPrefs[PREF_PENDING_DONE] ?: emptySet()
            val errorText = widgetPrefs[PREF_ERROR_MESSAGE]

            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                if (snapshot == null) {
                    LoadingWidgetPlaceholder()
                } else {
                    val snap = snapshot!!
                    val effectiveNowMs = maxOf(
                        snap.generatedAtMs.takeIf { it > 0L } ?: 0L,
                        tickNowMs,
                    )
                    val today = Instant.ofEpochMilli(effectiveNowMs).atZone(zoneId).toLocalDate()
                    TodayTasksWidgetContent(
                        solarHeader = TodoFormatting.formatSolarHeader(today),
                        lunarHeader = TodoFormatting.formatLunarHeader(today),
                        snapshot = snap,
                        nowMs = effectiveNowMs,
                        zoneId = zoneId,
                        pendingDoneIds = pendingDoneIds,
                        errorText = errorText,
                        showCompleted = showCompleted,
                        showInbox = showInbox,
                    )
                }
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                TodayWidgetStaticPreview()
            }
        }
    }

    companion object {
        val SIZE_2X2 = DpSize(110.dp, 110.dp)
        val SIZE_4X2 = DpSize(250.dp, 110.dp)
        val SIZE_4X3 = DpSize(250.dp, 180.dp)
        val SIZE_4X4 = DpSize(250.dp, 260.dp)

        val PREF_PENDING_DONE = stringSetPreferencesKey("today_pending_done")
        val PREF_ERROR_MESSAGE = stringPreferencesKey("today_error_message")
    }
}

private sealed interface WidgetFeedEntry {
    val key: String

    data class SectionHeader(
        override val key: String,
        val title: String,
        val tint: ColorProvider,
    ) : WidgetFeedEntry

    data class TaskRow(
        override val key: String,
        val item: OccurrenceWithTask,
        val isCompletedSection: Boolean = false,
    ) : WidgetFeedEntry
}

@Composable
private fun LockedWidgetPlaceholder() {
    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "解锁后显示待办",
            style = TextStyle(
                color = TodoGlanceColors.textSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
private fun LoadingWidgetPlaceholder() {
    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "正在加载今日待办…",
            style = TextStyle(
                color = TodoGlanceColors.textSecondary,
                fontSize = 12.sp,
            ),
        )
    }
}

@Composable
private fun TodayTasksWidgetContent(
    solarHeader: String,
    lunarHeader: String,
    snapshot: TodayWidgetSnapshot,
    nowMs: Long,
    zoneId: ZoneId,
    pendingDoneIds: Set<String>,
    errorText: String?,
    showCompleted: Boolean,
    showInbox: Boolean,
) {
    val size = LocalSize.current
    val context = LocalContext.current
    val isCompactSquare = size.width < 200.dp
    val isTall = size.height >= 230.dp
    val isMedium = size.height >= 165.dp && !isTall

    val openTodayIntent = Intent(Intent.ACTION_VIEW, Uri.parse("todoassistant://tab/today"), context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val openQuickAddIntent = Intent(context, QuickAddActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }

    if (isCompactSquare) {
        TodayCompactSquareContent(
            solarHeader = solarHeader,
            snapshot = snapshot,
            nowMs = nowMs,
            zoneId = zoneId,
            openTodayIntent = openTodayIntent,
            openQuickAddIntent = openQuickAddIntent,
        )
        return
    }

    val maxRows = when {
        isTall -> 7
        isMedium -> 5
        else -> 3
    }
    val showGroupHeaders = isMedium || isTall

    val allCandidateRows = buildList {
        addAll(snapshot.needsAttention)
        addAll(snapshot.activeTimers)
        addAll(snapshot.todayPending)
        if (showInbox) addAll(snapshot.inboxItems)
        if (showCompleted) addAll(snapshot.todayCompleted)
    }
    val totalCount = allCandidateRows.size

    val entries = buildList<WidgetFeedEntry> {
        var remaining = maxRows
        fun appendGroup(headerKey: String, title: String, tint: ColorProvider, items: List<OccurrenceWithTask>, completed: Boolean = false) {
            if (items.isEmpty() || remaining <= 0) return
            if (showGroupHeaders) {
                add(WidgetFeedEntry.SectionHeader(key = "hdr_$headerKey", title = title, tint = tint))
            }
            for (item in items.take(remaining)) {
                add(WidgetFeedEntry.TaskRow(key = "row_${item.occurrence.id}", item = item, isCompletedSection = completed))
                remaining--
            }
        }
        appendGroup("attention", "需要处理", TodoGlanceColors.danger, snapshot.needsAttention)
        appendGroup("timers", "计时中", TodoGlanceColors.warning, snapshot.activeTimers)
        appendGroup("today", "今日待办", TodoGlanceColors.textSecondary, snapshot.todayPending)
        if (showInbox) {
            appendGroup("inbox", "收件箱", TodoGlanceColors.textSecondary, snapshot.inboxItems)
        }
        if (showCompleted) {
            appendGroup("done", "已完成", TodoGlanceColors.success, snapshot.todayCompleted, completed = true)
        }
    }
    val displayedRows = entries.count { it is WidgetFeedEntry.TaskRow }
    val hiddenMoreCount = (totalCount - displayedRows).coerceAtLeast(0)

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
    ) {
        // Header
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = GlanceModifier
                    .defaultWeight()
                    .clickable(actionStartActivity(openTodayIntent)),
            ) {
                Text(
                    text = solarHeader,
                    style = TextStyle(
                        color = TodoGlanceColors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                val compactLunar = if (snapshot.overdueCount > 0 && lunarHeader.contains(' ')) {
                    lunarHeader.substringAfterLast(' ')
                } else {
                    lunarHeader
                }
                val subLine = buildString {
                    if (compactLunar.isNotBlank()) {
                        append(compactLunar)
                        append(" · ")
                    }
                    when {
                        snapshot.overdueCount > 0 -> append("待处理 ${snapshot.overdueCount} · 今日 ${snapshot.todayPendingCount}")
                        snapshot.totalAttentionCount > 0 -> append("待处理 ${snapshot.totalAttentionCount} 项")
                        else -> append("今日全部清空")
                    }
                }
                Text(
                    text = subLine,
                    style = TextStyle(
                        color = if (snapshot.overdueCount > 0) TodoGlanceColors.danger else TodoGlanceColors.textSecondary,
                        fontSize = 11.sp,
                    ),
                    maxLines = 1,
                )
            }

            // Subtle 16dp refresh icon ONLY on 4x3+ (01 §8.4)
            if (isMedium || isTall) {
                Box(
                    modifier = GlanceModifier
                        .size(28.dp)
                        .cornerRadius(14.dp)
                        .clickable(actionRunCallback<RefreshTodayWidgetAction>()),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "↻",
                        style = TextStyle(
                            color = TodoGlanceColors.textSecondary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
                Spacer(modifier = GlanceModifier.width(4.dp))
            }

            // Quick Add "+" button
            Box(
                modifier = GlanceModifier
                    .size(30.dp)
                    .background(TodoGlanceColors.accent)
                    .cornerRadius(15.dp)
                    .clickable(actionStartActivity(openQuickAddIntent)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = TextStyle(
                        color = TodoGlanceColors.onAccent,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }

        if (!errorText.isNullOrBlank()) {
            Spacer(modifier = GlanceModifier.height(4.dp))
            Box(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .background(TodoGlanceColors.dangerContainer)
                    .cornerRadius(8.dp)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = errorText,
                    style = TextStyle(
                        color = TodoGlanceColors.danger,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
            }
        }

        Spacer(modifier = GlanceModifier.height(8.dp))

        if (entries.isEmpty()) {
            TodayWidgetEmptyState(
                tomorrowFirst = snapshot.tomorrowFirstItem,
                zoneId = zoneId,
                openQuickAddIntent = openQuickAddIntent,
                openTodayIntent = openTodayIntent,
            )
        } else {
            // P0-1: HyperOS 4.0 Flutter-bridged RemoteViews collapses Glance LazyColumn (ListView)
            // to 0px height. Since widgets render a small capped count (3/5/7 rows), render via
            // chunked static Columns (<= 5 children per Column to stay well under Glance's 10-child cap).
            Column(modifier = GlanceModifier.defaultWeight().fillMaxWidth()) {
                entries.chunked(5).forEach { chunk ->
                    Column(modifier = GlanceModifier.fillMaxWidth()) {
                        chunk.forEach { entry ->
                            when (entry) {
                                is WidgetFeedEntry.SectionHeader -> {
                                    Text(
                                        text = entry.title,
                                        style = TextStyle(
                                            color = entry.tint,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                        ),
                                        modifier = GlanceModifier.padding(top = 4.dp, bottom = 3.dp),
                                        maxLines = 1,
                                    )
                                }

                                is WidgetFeedEntry.TaskRow -> {
                                    val isOptimisticDone = entry.item.occurrence.id in pendingDoneIds
                                    Column(modifier = GlanceModifier.fillMaxWidth()) {
                                        TodayWidgetTaskRow(
                                            item = entry.item,
                                            nowMs = nowMs,
                                            zoneId = zoneId,
                                            isOptimisticDone = isOptimisticDone,
                                            isAlreadyDone = entry.isCompletedSection,
                                            timerStartedAtMs = snapshot.timerStartedAtMap[entry.item.occurrence.id],
                                        )
                                        Spacer(modifier = GlanceModifier.height(4.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (hiddenMoreCount > 0 || isTall) {
                Row(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .clickable(actionStartActivity(openTodayIntent)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (hiddenMoreCount > 0) "还有 $hiddenMoreCount 项 ›" else "查看全部今日待办 ›",
                        style = TextStyle(
                            color = TodoGlanceColors.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun TodayCompactSquareContent(
    solarHeader: String,
    snapshot: TodayWidgetSnapshot,
    nowMs: Long,
    zoneId: ZoneId,
    openTodayIntent: Intent,
    openQuickAddIntent: Intent,
) {
    val context = LocalContext.current
    val nextItem = snapshot.needsAttention.firstOrNull()
        ?: snapshot.activeTimers.firstOrNull()
        ?: snapshot.todayPending.firstOrNull()

    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(12.dp)
            .clickable(actionStartActivity(openTodayIntent)),
    ) {
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = solarHeader,
                    style = TextStyle(
                        color = TodoGlanceColors.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                Text(
                    text = if (snapshot.totalAttentionCount > 0) "${snapshot.totalAttentionCount} 项待办" else "全部完成",
                    style = TextStyle(
                        color = TodoGlanceColors.textSecondary,
                        fontSize = 11.sp,
                    ),
                    maxLines = 1,
                )
            }
            Box(
                modifier = GlanceModifier
                    .size(24.dp)
                    .background(TodoGlanceColors.accent)
                    .cornerRadius(12.dp)
                    .clickable(actionStartActivity(openQuickAddIntent)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = TextStyle(
                        color = TodoGlanceColors.onAccent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }

        Spacer(modifier = GlanceModifier.height(6.dp))

        if (nextItem != null) {
            val presentation = ReminderPresentation.of(
                occurrence = nextItem.occurrence,
                task = nextItem.task,
                nowMs = nowMs,
                zone = zoneId,
                timerStartedAtMs = snapshot.timerStartedAtMap[nextItem.occurrence.id],
            )
            val detailIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("todoassistant://occurrence/${nextItem.occurrence.id}"),
                context,
                MainActivity::class.java,
            ).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            Column(
                modifier = GlanceModifier
                    .defaultWeight()
                    .fillMaxWidth()
                    .background(TodoGlanceColors.surfaceMuted)
                    .cornerRadius(12.dp)
                    .padding(8.dp)
                    .clickable(actionStartActivity(detailIntent)),
            ) {
                val dueMs = nextItem.occurrence.snoozeUntilMs ?: nextItem.occurrence.scheduledAtMs
                val timePart = dueMs?.let { TodoFormatting.formatEpochTime(it, zoneId) }.orEmpty()
                val badgeText = when (presentation.kind) {
                    PresentationKind.TIMER_RUNNING -> "计时中"
                    PresentationKind.TIMER_OVERTIME -> "计时超时"
                    PresentationKind.OVERDUE, PresentationKind.PAST_DUE_TODAY, PresentationKind.ALARM_RINGING, PresentationKind.MISSED -> "待处理"
                    else -> if (timePart.isNotBlank()) "下一项 · $timePart" else "下一项"
                }
                val badgeColor = when (presentation.kind) {
                    PresentationKind.OVERDUE, PresentationKind.PAST_DUE_TODAY,
                    PresentationKind.ALARM_RINGING, PresentationKind.TIMER_OVERTIME, PresentationKind.MISSED -> TodoGlanceColors.danger
                    PresentationKind.TIMER_RUNNING -> TodoGlanceColors.warning
                    else -> TodoGlanceColors.accent
                }
                Text(
                    text = badgeText,
                    style = TextStyle(
                        color = badgeColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    maxLines = 1,
                )
                Spacer(modifier = GlanceModifier.height(2.dp))
                Text(
                    text = nextItem.task.title,
                    style = TextStyle(
                        color = TodoGlanceColors.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    maxLines = 1,
                )
                Spacer(modifier = GlanceModifier.height(2.dp))
                if (presentation.chronometer != null) {
                    WidgetChronometerView(
                        context = context,
                        dueMs = presentation.chronometer.baseEpochMs,
                        nowMs = nowMs,
                        isCountDown = presentation.chronometer.countDown,
                        large = false,
                    )
                } else {
                    Text(
                        text = presentation.subtitle,
                        style = TextStyle(
                            color = TodoGlanceColors.textSecondary,
                            fontSize = 11.sp,
                        ),
                        maxLines = 1,
                    )
                }
            }
        } else {
            Box(
                modifier = GlanceModifier.defaultWeight().fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "今天没有待办 🎉",
                    style = TextStyle(
                        color = TodoGlanceColors.textSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }

        if (snapshot.overdueCount > 0 || snapshot.activeTimerCount > 0) {
            Spacer(modifier = GlanceModifier.height(6.dp))
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                if (snapshot.overdueCount > 0) {
                    Box(
                        modifier = GlanceModifier
                            .background(TodoGlanceColors.dangerContainer)
                            .cornerRadius(8.dp)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "待处理 ${snapshot.overdueCount}",
                            style = TextStyle(
                                color = TodoGlanceColors.danger,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }
                    Spacer(modifier = GlanceModifier.width(4.dp))
                }
                if (snapshot.activeTimerCount > 0) {
                    Box(
                        modifier = GlanceModifier
                            .background(TodoGlanceColors.warningContainer)
                            .cornerRadius(8.dp)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = "计时 ${snapshot.activeTimerCount}",
                            style = TextStyle(
                                color = TodoGlanceColors.warning,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TodayWidgetEmptyState(
    tomorrowFirst: OccurrenceWithTask?,
    zoneId: ZoneId,
    openQuickAddIntent: Intent,
    openTodayIntent: Intent,
) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .clickable(actionStartActivity(openTodayIntent)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "今天没有待办 🎉",
            style = TextStyle(
                color = TodoGlanceColors.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
        if (tomorrowFirst != null) {
            Spacer(modifier = GlanceModifier.height(4.dp))
            val dueMs = tomorrowFirst.occurrence.snoozeUntilMs ?: tomorrowFirst.occurrence.scheduledAtMs
            val timeText = dueMs?.let { TodoFormatting.formatEpochTime(it, zoneId) }.orEmpty()
            Text(
                text = "明天第一项：${if (timeText.isNotBlank()) "$timeText " else ""}${tomorrowFirst.task.title}",
                style = TextStyle(
                    color = TodoGlanceColors.textSecondary,
                    fontSize = 11.sp,
                ),
                maxLines = 1,
            )
        }
        Spacer(modifier = GlanceModifier.height(8.dp))
        Box(
            modifier = GlanceModifier
                .background(TodoGlanceColors.accentContainer)
                .cornerRadius(10.dp)
                .clickable(actionStartActivity(openQuickAddIntent))
                .padding(horizontal = 12.dp, vertical = 5.dp),
        ) {
            Text(
                text = "+ 添加",
                style = TextStyle(
                    color = TodoGlanceColors.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
        }
    }
}

@Composable
private fun TodayWidgetTaskRow(
    item: OccurrenceWithTask,
    nowMs: Long,
    zoneId: ZoneId,
    isOptimisticDone: Boolean,
    isAlreadyDone: Boolean,
    timerStartedAtMs: Long?,
) {
    val context = LocalContext.current
    val presentation = ReminderPresentation.of(
        occurrence = item.occurrence,
        task = item.task,
        nowMs = nowMs,
        zone = zoneId,
        timerStartedAtMs = timerStartedAtMs,
    )
    val checked = isOptimisticDone || isAlreadyDone
    val isUrgent = presentation.kind == PresentationKind.OVERDUE ||
        presentation.kind == PresentationKind.PAST_DUE_TODAY ||
        presentation.kind == PresentationKind.ALARM_RINGING ||
        presentation.kind == PresentationKind.TIMER_OVERTIME ||
        presentation.kind == PresentationKind.MISSED
    val isTimer = item.task.triggerType == TriggerType.TIMER

    val rowBg = when {
        checked -> TodoGlanceColors.successContainer
        isUrgent -> TodoGlanceColors.dangerContainer
        isTimer -> TodoGlanceColors.warningContainer
        else -> TodoGlanceColors.surfaceMuted
    }
    val checkColor = when {
        checked -> TodoGlanceColors.success
        isUrgent -> TodoGlanceColors.danger
        item.task.ackMode != AckMode.NOTIFY -> TodoGlanceColors.accent
        else -> TodoGlanceColors.textSecondary
    }
    val timeColor = when {
        checked -> TodoGlanceColors.success
        isUrgent -> TodoGlanceColors.danger
        isTimer -> TodoGlanceColors.warning
        else -> TodoGlanceColors.textSecondary
    }

    val detailIntent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("todoassistant://occurrence/${item.occurrence.id}"),
        context,
        MainActivity::class.java,
    ).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }

    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .height(38.dp)
            .background(rowBg)
            .cornerRadius(12.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 40dp touch target for checkmark
        Box(
            modifier = GlanceModifier
                .size(34.dp)
                .cornerRadius(17.dp)
                .then(
                    if (!checked) {
                        GlanceModifier.clickable(
                            actionRunCallback<CompleteOccurrenceWidgetAction>(
                                actionParametersOf(CompleteOccurrenceWidgetAction.KEY_OCCURRENCE_ID to item.occurrence.id),
                            ),
                        )
                    } else {
                        GlanceModifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = GlanceModifier
                    .size(20.dp)
                    .background(if (checked) TodoGlanceColors.success else TodoGlanceColors.surfaceElevated)
                    .cornerRadius(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (checked) "✓" else "○",
                    style = TextStyle(
                        color = if (checked) TodoGlanceColors.onAccent else checkColor,
                        fontSize = if (checked) 12.sp else 14.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }

        Spacer(modifier = GlanceModifier.width(4.dp))

        Text(
            text = item.task.title,
            style = TextStyle(
                color = if (checked) TodoGlanceColors.textSecondary else TodoGlanceColors.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                textDecoration = if (checked) TextDecoration.LineThrough else TextDecoration.None,
            ),
            maxLines = 1,
            modifier = GlanceModifier
                .defaultWeight()
                .clickable(actionStartActivity(detailIntent)),
        )

        Spacer(modifier = GlanceModifier.width(6.dp))

        if (!checked && presentation.chronometer != null) {
            WidgetChronometerView(
                context = context,
                dueMs = presentation.chronometer.baseEpochMs,
                nowMs = nowMs,
                isCountDown = presentation.chronometer.countDown,
                large = false,
            )
        } else {
            val dueMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs
            val rightLabel = when {
                checked -> "已完成"
                presentation.kind == PresentationKind.UPCOMING && dueMs != null -> TodoFormatting.formatEpochTime(dueMs, zoneId)
                else -> presentation.subtitle
            }
            Text(
                text = rightLabel,
                style = TextStyle(
                    color = timeColor,
                    fontSize = 11.sp,
                    fontWeight = if (isUrgent || isTimer) FontWeight.Bold else FontWeight.Medium,
                ),
                maxLines = 1,
                modifier = GlanceModifier.clickable(actionStartActivity(detailIntent)),
            )
        }
    }
}

@Composable
internal fun WidgetChronometerView(
    context: Context,
    dueMs: Long,
    nowMs: Long,
    isCountDown: Boolean,
    large: Boolean,
) {
    // P0-2: On HyperOS 3/4 (Flutter-bridged RemoteViews launcher), RemoteViews Chronometer
    // displays `elapsedRealtime + remaining` (~100h+) and re-inflates the widget every second.
    // Render crisp minute-level native Glance text refreshed on minute rollovers instead.
    if (HyperIslandSupport.usesStaticWidgetTimerCountdown(context)) {
        val label = formatStaticWidgetTimerLabel(
            dueMs = dueMs,
            nowMs = nowMs,
            isCountDown = isCountDown,
            large = large,
        )
        Text(
            text = label,
            style = TextStyle(
                color = if (isCountDown) TodoGlanceColors.warning else TodoGlanceColors.danger,
                fontSize = if (large) 24.sp else 11.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
        return
    }

    val layoutRes = when {
        large && isCountDown -> R.layout.widget_chronometer_large
        large && !isCountDown -> R.layout.widget_chronometer_large_overtime
        !large && isCountDown -> R.layout.widget_chronometer
        else -> R.layout.widget_chronometer_overtime
    }
    val baseElapsed = SystemClock.elapsedRealtime() + (dueMs - nowMs)
    val remoteViews = RemoteViews(context.packageName, layoutRes).apply {
        val format = if (!isCountDown) "超时 %s" else null
        setChronometer(R.id.widget_chronometer, baseElapsed, format, true)
        setChronometerCountDown(R.id.widget_chronometer, isCountDown)
    }
    AndroidRemoteViews(remoteViews)
}

internal fun formatStaticWidgetTimerLabel(
    dueMs: Long,
    nowMs: Long,
    isCountDown: Boolean,
    large: Boolean,
): String {
    return if (isCountDown) {
        val remMs = (dueMs - nowMs).coerceAtLeast(0L)
        if (remMs < 60_000L) {
            if (large) "不足 1 分钟" else "<1分"
        } else {
            val totalMins = ((remMs + 59_999L) / 60_000L).toInt()
            val hours = totalMins / 60
            val mins = totalMins % 60
            when {
                hours > 0 && mins > 0 -> if (large) "剩 ${hours} 小时 ${mins} 分" else "剩 ${hours}h${mins}m"
                hours > 0 -> if (large) "剩 ${hours} 小时" else "剩 ${hours}h"
                else -> if (large) "剩 ${mins} 分钟" else "剩 ${mins}分"
            }
        }
    } else {
        val overMs = (nowMs - dueMs).coerceAtLeast(0L)
        val totalMins = (overMs / 60_000L).toInt()
        when {
            totalMins <= 0 -> if (large) "刚刚到点" else "已到点"
            totalMins >= 60 -> {
                val hours = totalMins / 60
                val mins = totalMins % 60
                if (large) "已超时 ${hours}h${mins}m" else "超时 ${hours}h${mins}m"
            }
            else -> if (large) "已超时 ${totalMins} 分钟" else "超时 ${totalMins}分"
        }
    }
}

@Composable
private fun TodayWidgetStaticPreview() {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
    ) {
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = "12月1日 周二",
                    style = TextStyle(
                        color = TodoGlanceColors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                Text(
                    text = "冬月十二 · 待处理 3 项",
                    style = TextStyle(
                        color = TodoGlanceColors.textSecondary,
                        fontSize = 11.sp,
                    ),
                )
            }
            Box(
                modifier = GlanceModifier
                    .size(30.dp)
                    .background(TodoGlanceColors.accent)
                    .cornerRadius(15.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = TextStyle(
                        color = TodoGlanceColors.onAccent,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
        Spacer(modifier = GlanceModifier.height(10.dp))
        PreviewRowStub("提交周报并同步进度", "15:00", TodoGlanceColors.accent)
        Spacer(modifier = GlanceModifier.height(6.dp))
        PreviewRowStub("洗衣服", "剩 12:34", TodoGlanceColors.warning)
        Spacer(modifier = GlanceModifier.height(6.dp))
        PreviewRowStub("晚上取快递", "20:00", TodoGlanceColors.textSecondary)
    }
}

@Composable
private fun PreviewRowStub(title: String, time: String, accent: ColorProvider) {
    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .height(36.dp)
            .background(TodoGlanceColors.surfaceMuted)
            .cornerRadius(12.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "○  $title",
            style = TextStyle(
                color = TodoGlanceColors.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            ),
            modifier = GlanceModifier.defaultWeight(),
            maxLines = 1,
        )
        Text(
            text = time,
            style = TextStyle(
                color = accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            ),
            maxLines = 1,
        )
    }
}

class CompleteOccurrenceWidgetAction : ActionCallback {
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

        // 1. Optimistic state: show green check + strikethrough immediately
        runCatching {
            updateAppWidgetState(context, glanceId) { prefs ->
                val next = (prefs[TodayTasksWidget.PREF_PENDING_DONE] ?: emptySet()) + occId
                prefs[TodayTasksWidget.PREF_PENDING_DONE] = next
                prefs.remove(TodayTasksWidget.PREF_ERROR_MESSAGE)
            }
            TodayTasksWidget().update(context, glanceId)
        }

        // 2. Persist mutation directly before receiver completes
        val succeeded = runCatching {
            val result = entryPoint.todoRepository().markDone(occId) != null
            if (result) {
                entryPoint.timerNotifier().sync()
                entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
            }
            result
        }.onFailure { err ->
            Log.e(TAG, "WIDGET_COMPLETE_ERROR occId=$occId err=${err.message}", err)
        }.getOrDefault(false)

        if (succeeded) {
            delay(850L)
            runCatching {
                updateAppWidgetState(context, glanceId) { prefs ->
                    val next = (prefs[TodayTasksWidget.PREF_PENDING_DONE] ?: emptySet()) - occId
                    prefs[TodayTasksWidget.PREF_PENDING_DONE] = next
                }
            }
            entryPoint.widgetUpdater().updateAllWidgets()
            if (entryPoint.syncEngine().isPaired()) {
                withTimeoutOrNull(4_000L) {
                    entryPoint.syncEngine().syncNow("widget_done")
                }
            }
        } else {
            // Rollback optimistic checkmark and surface brief failure indicator
            runCatching {
                updateAppWidgetState(context, glanceId) { prefs ->
                    val next = (prefs[TodayTasksWidget.PREF_PENDING_DONE] ?: emptySet()) - occId
                    prefs[TodayTasksWidget.PREF_PENDING_DONE] = next
                    prefs[TodayTasksWidget.PREF_ERROR_MESSAGE] = "操作失败，请重试或打开应用"
                }
                TodayTasksWidget().update(context, glanceId)
                delay(2_500L)
                updateAppWidgetState(context, glanceId) { prefs ->
                    prefs.remove(TodayTasksWidget.PREF_ERROR_MESSAGE)
                }
                TodayTasksWidget().update(context, glanceId)
            }
        }
    }

    companion object {
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
        private const val TAG = "TodoWidgets"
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
        runCatching {
            if (entryPoint.syncEngine().isPaired()) {
                withTimeoutOrNull(4_000L) {
                    entryPoint.syncEngine().syncNow("widget_manual_refresh")
                }
            }
            entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
            entryPoint.widgetUpdater().updateAllWidgets()
        }.onFailure { err ->
            Log.w(TAG, "WIDGET_REFRESH_ERROR err=${err.message}")
        }
    }

    companion object {
        private const val TAG = "TodoWidgets"
    }
}
