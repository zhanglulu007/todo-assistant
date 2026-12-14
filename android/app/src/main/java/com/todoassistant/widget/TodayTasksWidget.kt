package com.todoassistant.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.UserManager
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StrikethroughSpan
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.state.PreferencesGlanceStateDefinition
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.todoassistant.BuildConfig
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.TodayWidgetSnapshot
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.AckMode
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.presentation.PresentationAccent
import com.todoassistant.domain.presentation.PresentationKind
import com.todoassistant.domain.presentation.ReminderPresentation
import com.todoassistant.platform.dnd.DndSnapshot
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.OccurrenceActionReceiver
import com.todoassistant.reminder.notify.NotificationIds
import com.todoassistant.ui.components.TaskRowModel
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
 * Glance Today Tasks Widget backed by native XML RemoteViews (`SizeMode.Exact`) for sharp typography
 * (`includeFontPadding=false`, `tnum`, bounded font scale), zero bottom clipping, zero artificial bottom
 * void, and responsive layouts across 2×2 / 3×2 / 3×3 / 4×2 / 4×3 / 4×4.
 */
class TodayTasksWidget : GlanceAppWidget() {

    override val stateDefinition = PreferencesGlanceStateDefinition

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val userUnlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!userUnlocked) {
            provideContent {
                GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                    LockedWidgetPlaceholder(TodoGlanceColors.paletteFor("system"))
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
        val dndMonitor = entryPoint.systemDndMonitor()
        val widgetUpdater = entryPoint.widgetUpdater()
        val zoneId = ZoneId.systemDefault()
        val appWidgetId = runCatching {
            GlanceAppWidgetManager(context).getAppWidgetId(id)
        }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)

        val initialDay = LocalDate.now(zoneId)
        val initialSnapshot = runCatching { repo.observeTodayWidgetSnapshot(zoneId, initialDay).first() }.getOrNull()
        val initialShowCompleted = runCatching { prefsRepo.todayWidgetShowCompletedFlow.first() }.getOrDefault(false)
        val initialShowInbox = runCatching { prefsRepo.todayWidgetShowInboxFlow.first() }.getOrDefault(false)
        val initialThemeMode = prefsRepo.cachedThemeMode
        val initialDnd = dndMonitor.readSnapshot()

        provideContent {
            val refreshTickMs by widgetUpdater.refreshTickFlow.collectAsState()
            val tickNowMs = refreshTickMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            val currentDay = Instant.ofEpochMilli(tickNowMs).atZone(zoneId).toLocalDate()
            val snapshotFlow = remember(zoneId, currentDay) {
                repo.observeTodayWidgetSnapshot(zoneId, currentDay)
            }
            val showCompletedFlow = remember { prefsRepo.todayWidgetShowCompletedFlow }
            val showInboxFlow = remember { prefsRepo.todayWidgetShowInboxFlow }
            val themeModeFlow = remember { prefsRepo.themeModeFlow }

            val snapshot by snapshotFlow.collectAsState(initial = initialSnapshot)
            val showCompleted by showCompletedFlow.collectAsState(initial = initialShowCompleted)
            val showInbox by showInboxFlow.collectAsState(initial = initialShowInbox)
            val themeMode by themeModeFlow.collectAsState(initial = initialThemeMode)
            val dndSnapshot by dndMonitor.snapshot.collectAsState(initial = initialDnd)

            val palette = remember(themeMode) { TodoGlanceColors.paletteFor(themeMode) }
            val widgetPrefs = currentState<Preferences>()
            val nowMs = maxOf(
                snapshot?.generatedAtMs?.takeIf { it > 0L } ?: 0L,
                tickNowMs,
            )
            val pendingDoneIds = extractLivePendingDoneIds(widgetPrefs[PREF_PENDING_DONE], nowMs)

            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                if (snapshot == null) {
                    LoadingWidgetPlaceholder(palette)
                } else {
                    val snap = snapshot!!
                    val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate()
                    TodayTasksWidgetContent(
                        appWidgetId = appWidgetId,
                        solarHeader = TodoFormatting.formatSolarHeader(today),
                        lunarShort = TodoFormatting.formatLunarMonthDay(today),
                        snapshot = snap,
                        dnd = dndSnapshot,
                        nowMs = nowMs,
                        zoneId = zoneId,
                        pendingDoneIds = pendingDoneIds,
                        showCompleted = showCompleted,
                        showInbox = showInbox,
                        themeMode = themeMode,
                    )
                }
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                TodayWidgetStaticPreview(DevicePreferencesRepository.THEME_MODE_SYSTEM)
            }
        }
    }

    companion object {
        val PREF_PENDING_DONE = stringSetPreferencesKey("today_pending_done")
        val PREF_ERROR_MESSAGE = stringPreferencesKey("today_error_message")
        val PREF_ERROR_TIMESTAMP_MS = longPreferencesKey("today_error_ts_ms")
        const val OPTIMISTIC_TTL_MS = 3_000L

        internal fun encodePendingDone(occurrenceId: String, nowMs: Long): String = "$occurrenceId|$nowMs"

        internal fun extractLivePendingDoneIds(rawSet: Set<String>?, nowMs: Long): Set<String> {
            if (rawSet.isNullOrEmpty()) return emptySet()
            val result = LinkedHashSet<String>()
            for (entry in rawSet) {
                val sep = entry.indexOf('|')
                if (sep > 0) {
                    val occId = entry.substring(0, sep)
                    val ts = entry.substring(sep + 1).toLongOrNull() ?: 0L
                    if (ts > 0L && nowMs - ts <= OPTIMISTIC_TTL_MS) {
                        result.add(occId)
                    }
                }
            }
            return result
        }
    }
}

private data class TodayGroupSpec(
    val key: String,
    val title: String,
    val tintColor: Int,
    val items: List<OccurrenceWithTask>,
    val isCompleted: Boolean = false,
)

private data class RenderedRowSlot(
    val item: OccurrenceWithTask,
    val isCompletedSection: Boolean,
)

private data class RowViewIds(
    val boxId: Int,
    val checkWrapId: Int,
    val checkId: Int,
    val titleId: Int,
    val timeId: Int,
)

private val TODAY_ROW_SLOTS = arrayOf(
    RowViewIds(R.id.row1_box, R.id.row1_check_wrap, R.id.row1_check, R.id.row1_title, R.id.row1_time),
    RowViewIds(R.id.row2_box, R.id.row2_check_wrap, R.id.row2_check, R.id.row2_title, R.id.row2_time),
    RowViewIds(R.id.row3_box, R.id.row3_check_wrap, R.id.row3_check, R.id.row3_title, R.id.row3_time),
    RowViewIds(R.id.row4_box, R.id.row4_check_wrap, R.id.row4_check, R.id.row4_title, R.id.row4_time),
    RowViewIds(R.id.row5_box, R.id.row5_check_wrap, R.id.row5_check, R.id.row5_title, R.id.row5_time),
    RowViewIds(R.id.row6_box, R.id.row6_check_wrap, R.id.row6_check, R.id.row6_title, R.id.row6_time),
)

@Composable
private fun LockedWidgetPlaceholder(palette: WidgetPalette) {
    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(palette.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "解锁后显示待办",
            style = TextStyle(color = palette.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
private fun LoadingWidgetPlaceholder(palette: WidgetPalette) {
    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(palette.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "正在加载今日待办…",
            style = TextStyle(color = palette.textSecondary, fontSize = 12.sp),
        )
    }
}

@Composable
private fun TodayTasksWidgetContent(
    appWidgetId: Int,
    solarHeader: String,
    lunarShort: String,
    snapshot: TodayWidgetSnapshot,
    dnd: DndSnapshot,
    nowMs: Long,
    zoneId: ZoneId,
    pendingDoneIds: Set<String>,
    showCompleted: Boolean,
    showInbox: Boolean,
    themeMode: String,
) {
    val size = LocalSize.current
    val context = LocalContext.current
    val theme = WidgetThemeSpec.resolve(context, themeMode)
    val rawFontScale = context.resources.configuration.fontScale.coerceIn(0.85f, 1.50f)
    val textScale = WidgetThemeSpec.effectiveTextScale(rawFontScale)
    val portraitMaxHeightDp = if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
        runCatching {
            AppWidgetManager.getInstance(context)
                .getAppWidgetOptions(appWidgetId)
                .getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
                .toFloat()
        }.getOrDefault(0f)
    } else {
        0f
    }

    if (BuildConfig.DEBUG) {
        Log.d(
            "TodoWidgetSize",
            "TodayTasksWidget LocalSize=${size.width.value}x${size.height.value}dp maxH=$portraitMaxHeightDp fontScale=$rawFontScale",
        )
    }

    val openTodayPi = pendingActivity(
        context = context,
        requestCode = 6_200_001,
        intent = Intent(Intent.ACTION_VIEW, Uri.parse("todoassistant://tab/today"), context, MainActivity::class.java),
    )
    val openDndPi = pendingActivity(
        context = context,
        requestCode = 6_200_002,
        intent = Intent(Intent.ACTION_VIEW, Uri.parse("todoassistant://settings/dnd"), context, MainActivity::class.java),
    )
    val openQuickAddPi = pendingActivity(
        context = context,
        requestCode = 6_200_003,
        intent = Intent(context, QuickAddActivity::class.java),
    )

    val widthDp = size.width.value
    val heightDp = maxOf(size.height.value, portraitMaxHeightDp)
    val isCompactSquare = widthDp < 195f

    val rv = if (isCompactSquare) {
        buildCompactTodayRemoteViews(
            context = context,
            solarHeader = solarHeader,
            snapshot = snapshot,
            dnd = dnd,
            nowMs = nowMs,
            zoneId = zoneId,
            showInbox = showInbox,
            theme = theme,
            textScale = textScale,
            openTodayPi = openTodayPi,
            openDndPi = openDndPi,
            openQuickAddPi = openQuickAddPi,
        )
    } else {
        buildStandardTodayRemoteViews(
            context = context,
            widthDp = widthDp,
            heightDp = heightDp,
            solarHeader = solarHeader,
            lunarShort = lunarShort,
            snapshot = snapshot,
            dnd = dnd,
            nowMs = nowMs,
            zoneId = zoneId,
            pendingDoneIds = pendingDoneIds,
            showCompleted = showCompleted,
            showInbox = showInbox,
            theme = theme,
            textScale = textScale,
            openTodayPi = openTodayPi,
            openDndPi = openDndPi,
            openQuickAddPi = openQuickAddPi,
        )
    }

    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .cornerRadius(android.R.dimen.system_app_widget_background_radius),
    ) {
        AndroidRemoteViews(rv, modifier = GlanceModifier.fillMaxSize())
    }
}

private fun buildCompactTodayRemoteViews(
    context: Context,
    solarHeader: String,
    snapshot: TodayWidgetSnapshot,
    dnd: DndSnapshot,
    nowMs: Long,
    zoneId: ZoneId,
    showInbox: Boolean,
    theme: WidgetThemeSpec,
    textScale: Float,
    openTodayPi: PendingIntent,
    openDndPi: PendingIntent,
    openQuickAddPi: PendingIntent,
): RemoteViews {
    val nextItem = snapshot.needsAttention.firstOrNull()
        ?: snapshot.activeTimers.firstOrNull()
        ?: snapshot.todayPending.firstOrNull()
        ?: if (showInbox) snapshot.inboxItems.firstOrNull() else null
    val attentionCount = snapshot.attentionCounts.needsAttention
    val totalActive = snapshot.attentionCounts.todayActionableTotal + snapshot.activeTimers.size
    val totalTimers = snapshot.attentionCounts.activeTimersTotal

    val solarParts = solarHeader.split(' ', limit = 2)
    val compactDateTitle = solarParts.firstOrNull().orEmpty().ifBlank { solarHeader }
    val compactWeekday = solarParts.getOrNull(1).orEmpty()

    val hasChips = attentionCount > 0 || totalTimers > 0

    return RemoteViews(context.packageName, R.layout.widget_today_compact).apply {
        setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
        setTextViewText(R.id.today_title, compactDateTitle)
        setTextColor(R.id.today_title, theme.textPrimary)
        setTextViewTextSize(
            R.id.today_title,
            TypedValue.COMPLEX_UNIT_DIP,
            (if (dnd.active) 14f else 14.5f) * textScale,
        )

        val statusPart = when {
            !dnd.canStrongAlarmAudiblyRing -> "⚠强提醒无声"
            totalActive > 0 -> "${totalActive}项待办"
            snapshot.todayCompleted.isNotEmpty() -> "已完成${snapshot.todayCompleted.size}项"
            else -> "已清空"
        }
        val subText = if (dnd.canStrongAlarmAudiblyRing && compactWeekday.isNotBlank()) {
            "$compactWeekday · $statusPart"
        } else {
            statusPart
        }
        setTextViewText(R.id.today_subtitle, subText)
        setTextColor(
            R.id.today_subtitle,
            if (!dnd.canStrongAlarmAudiblyRing || attentionCount > 0) theme.danger else theme.textTertiary,
        )
        setTextViewTextSize(R.id.today_subtitle, TypedValue.COMPLEX_UNIT_DIP, 11f * textScale)

        setOnClickPendingIntent(R.id.today_header_click, openTodayPi)
        setInt(R.id.today_add_btn, "setBackgroundResource", theme.circleAccentSoftBg)
        setOnClickPendingIntent(R.id.today_add_btn, openQuickAddPi)
        if (dnd.active) {
            setViewVisibility(R.id.today_dnd_btn, View.VISIBLE)
            setInt(R.id.today_dnd_btn, "setBackgroundResource", theme.circleMutedBg)
            setOnClickPendingIntent(R.id.today_dnd_btn, openDndPi)
        } else {
            setViewVisibility(R.id.today_dnd_btn, View.GONE)
        }

        setInt(R.id.today_next_card, "setBackgroundResource", theme.pillMutedBg)
        setInt(R.id.today_next_title, "setMaxLines", if (hasChips) 1 else 2)
        if (nextItem != null) {
            val rowModel = TaskRowModel.from(
                item = nextItem,
                nowMs = nowMs,
                zone = zoneId,
                timerStartedAtMs = snapshot.timerStartedAtMap[nextItem.occurrence.id],
            )
            val badgeColor = when (rowModel.indicatorAccent) {
                PresentationAccent.DANGER -> theme.danger
                PresentationAccent.WARNING -> theme.warningText
                PresentationAccent.SUCCESS -> theme.success
                else -> theme.accent
            }
            val badgeText = when (rowModel.presentation.kind) {
                PresentationKind.TIMER_RUNNING -> "计时中"
                PresentationKind.TIMER_OVERTIME -> "计时超时"
                PresentationKind.OVERDUE, PresentationKind.PAST_DUE_TODAY,
                PresentationKind.ALARM_RINGING, PresentationKind.MISSED,
                -> "需要处理"
                else -> "下一项"
            }
            val metaText = if (rowModel.presentation.chronometer != null) {
                formatStaticWidgetTimerLabel(
                    dueMs = rowModel.presentation.chronometer.baseEpochMs,
                    nowMs = nowMs,
                    isCountDown = rowModel.presentation.chronometer.countDown,
                    large = false,
                )
            } else {
                rowModel.presentation.subtitle
            }
            setViewVisibility(R.id.today_next_badge, View.VISIBLE)
            setTextViewText(R.id.today_next_badge, badgeText)
            setTextColor(R.id.today_next_badge, badgeColor)
            setTextViewTextSize(R.id.today_next_badge, TypedValue.COMPLEX_UNIT_DIP, 10.5f * textScale)
            setTextViewText(R.id.today_next_title, nextItem.task.title)
            setTextColor(R.id.today_next_title, theme.textPrimary)
            setTextViewTextSize(R.id.today_next_title, TypedValue.COMPLEX_UNIT_DIP, 13.5f * textScale)
            setViewVisibility(R.id.today_next_meta, View.VISIBLE)
            setTextViewText(R.id.today_next_meta, metaText)
            setTextColor(R.id.today_next_meta, theme.textSecondary)
            setTextViewTextSize(R.id.today_next_meta, TypedValue.COMPLEX_UNIT_DIP, 11f * textScale)

            val detailPi = pendingActivity(
                context = context,
                requestCode = 6_210_000 + (NotificationIds.stableHashPositive(nextItem.occurrence.id) % 50_000),
                intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("todoassistant://occurrence/${nextItem.occurrence.id}"),
                    context,
                    MainActivity::class.java,
                ),
            )
            setOnClickPendingIntent(R.id.today_next_card, detailPi)
        } else {
            val nextUpcoming = snapshot.tomorrowFirstItem
            setViewVisibility(R.id.today_next_badge, View.VISIBLE)
            setTextViewTextSize(R.id.today_next_badge, TypedValue.COMPLEX_UNIT_DIP, 10.5f * textScale)
            setTextViewTextSize(R.id.today_next_title, TypedValue.COMPLEX_UNIT_DIP, 13.5f * textScale)
            setViewVisibility(R.id.today_next_meta, View.VISIBLE)
            setTextViewTextSize(R.id.today_next_meta, TypedValue.COMPLEX_UNIT_DIP, 11f * textScale)
            if (nextUpcoming != null) {
                val dueMs = nextUpcoming.occurrence.snoozeUntilMs ?: nextUpcoming.occurrence.scheduledAtMs
                val whenLabel = dueMs?.let { ReminderPresentation.formatRelativeDateTime(it, nowMs, zoneId) }.orEmpty()
                setTextViewText(R.id.today_next_badge, "明日预告")
                setTextColor(R.id.today_next_badge, theme.accent)
                setTextViewText(R.id.today_next_title, nextUpcoming.task.title)
                setTextColor(R.id.today_next_title, theme.textPrimary)
                setTextViewText(R.id.today_next_meta, whenLabel.ifBlank { "明日待办" })
                setTextColor(R.id.today_next_meta, theme.textSecondary)
            } else if (snapshot.todayCompleted.isNotEmpty()) {
                setTextViewText(R.id.today_next_badge, "✓ 全部完成")
                setTextColor(R.id.today_next_badge, theme.success)
                setTextViewText(R.id.today_next_title, "已完成 ${snapshot.todayCompleted.size} 项")
                setTextColor(R.id.today_next_title, theme.textPrimary)
                setTextViewText(R.id.today_next_meta, "点 + 快速记录")
                setTextColor(R.id.today_next_meta, theme.textTertiary)
            } else {
                setTextViewText(R.id.today_next_badge, "今日已清空")
                setTextColor(R.id.today_next_badge, theme.success)
                setTextViewText(R.id.today_next_title, "今天没有待办")
                setTextColor(R.id.today_next_title, theme.textPrimary)
                setTextViewText(R.id.today_next_meta, "点 + 快速添加")
                setTextColor(R.id.today_next_meta, theme.textTertiary)
            }
            setOnClickPendingIntent(R.id.today_next_card, openTodayPi)
        }

        if (hasChips) {
            setViewVisibility(R.id.today_chips_row, View.VISIBLE)
            if (attentionCount > 0) {
                setViewVisibility(R.id.today_chip_attention, View.VISIBLE)
                setInt(R.id.today_chip_attention, "setBackgroundResource", theme.pillDangerSoftBg)
                setTextViewText(R.id.today_chip_attention, "待处理$attentionCount")
                setTextColor(R.id.today_chip_attention, theme.danger)
            } else {
                setViewVisibility(R.id.today_chip_attention, View.GONE)
            }
            if (totalTimers > 0) {
                val isOt = snapshot.overtimeTimerCount > 0
                setViewVisibility(R.id.today_chip_timer, View.VISIBLE)
                setInt(R.id.today_chip_timer, "setBackgroundResource", if (isOt) theme.pillDangerSoftBg else theme.pillWarningSoftBg)
                setTextViewText(R.id.today_chip_timer, "计时$totalTimers")
                setTextColor(R.id.today_chip_timer, if (isOt) theme.danger else theme.warningText)
            } else {
                setViewVisibility(R.id.today_chip_timer, View.GONE)
            }
        } else {
            setViewVisibility(R.id.today_chips_row, View.GONE)
        }
    }
}

private fun buildStandardTodayRemoteViews(
    context: Context,
    widthDp: Float,
    heightDp: Float,
    solarHeader: String,
    lunarShort: String,
    snapshot: TodayWidgetSnapshot,
    dnd: DndSnapshot,
    nowMs: Long,
    zoneId: ZoneId,
    pendingDoneIds: Set<String>,
    showCompleted: Boolean,
    showInbox: Boolean,
    theme: WidgetThemeSpec,
    textScale: Float,
    openTodayPi: PendingIntent,
    openDndPi: PendingIntent,
    openQuickAddPi: PendingIntent,
): RemoteViews {
    val hasDndDangerBanner = !dnd.canStrongAlarmAudiblyRing
    val candidateGroups = buildList {
        if (snapshot.needsAttention.isNotEmpty()) {
            add(TodayGroupSpec("attention", "需要处理", theme.danger, snapshot.needsAttention))
        }
        if (snapshot.activeTimers.isNotEmpty()) {
            add(TodayGroupSpec("timers", "计时中", theme.warningText, snapshot.activeTimers))
        }
        if (snapshot.todayPending.isNotEmpty()) {
            add(TodayGroupSpec("today", "今日待办", theme.textSecondary, snapshot.todayPending))
        }
        if (showInbox && snapshot.inboxItems.isNotEmpty()) {
            add(TodayGroupSpec("inbox", "收件箱", theme.textSecondary, snapshot.inboxItems))
        }
        if (showCompleted && snapshot.todayCompleted.isNotEmpty()) {
            add(TodayGroupSpec("done", "已完成", theme.success, snapshot.todayCompleted, isCompleted = true))
        }
    }
    val isShortCard = heightDp < 200f
    val actionableGroups = candidateGroups.filter { !it.isCompleted }
    val actionableTotal = actionableGroups.sumOf { it.items.size }
    val displayGroups = if (actionableTotal > 0) actionableGroups else candidateGroups

    // 3×2 fits 2 rows; 3×3 fits 4 crisp 34dp rows (+4dp gaps = 148dp inside 155dp list area, zero pill clipping);
    // 4×4+ dynamically scales to 5–6 rows.
    val maxRows = when {
        isShortCard -> if (hasDndDangerBanner) 1 else 2
        heightDp < 315f -> if (hasDndDangerBanner) 3 else 4
        else -> {
            val effectiveTallHeightDp = maxOf(heightDp, 330f)
            val available = (effectiveTallHeightDp - 21f - 47f - 8f - 6f - 22f - if (hasDndDangerBanner) 32f else 0f)
                .coerceAtLeast(34f)
            ((available + 4f) / 38f).toInt().coerceIn(5, TODAY_ROW_SLOTS.size)
        }
    }

    val renderedSlots = mutableListOf<RenderedRowSlot>()
    for (group in displayGroups) {
        for (item in group.items) {
            if (renderedSlots.size >= maxRows) break
            renderedSlots.add(RenderedRowSlot(item = item, isCompletedSection = group.isCompleted))
        }
        if (renderedSlots.size >= maxRows) break
    }

    val renderedActionable = renderedSlots.count { !it.isCompletedSection }
    val hiddenActionableCount = (actionableTotal - renderedActionable).coerceAtLeast(0)
    val needsAttentionCount = snapshot.attentionCounts.needsAttention
    val todayPendingCount = snapshot.attentionCounts.todayPending

    // Keep subtitle concise so it never ellipsizes beside the DND + Add buttons
    val subtitleLine = when {
        needsAttentionCount > 0 ->
            if (lunarShort.isNotBlank() && !dnd.active) "$lunarShort·待处理${needsAttentionCount}项" else "待处理${needsAttentionCount}项"
        snapshot.activeTimers.isNotEmpty() && todayPendingCount > 0 ->
            "计时${snapshot.activeTimers.size}·待办${todayPendingCount}项"
        todayPendingCount > 0 ->
            if (lunarShort.isNotBlank()) "$lunarShort·${todayPendingCount}项待办" else "${todayPendingCount}项待办"
        snapshot.activeTimers.isNotEmpty() ->
            if (lunarShort.isNotBlank()) "$lunarShort·计时中${snapshot.activeTimers.size}项" else "计时中${snapshot.activeTimers.size}项"
        snapshot.todayCompleted.isNotEmpty() ->
            if (lunarShort.isNotBlank()) "$lunarShort·已完成${snapshot.todayCompleted.size}项" else "已完成${snapshot.todayCompleted.size}项"
        else ->
            if (lunarShort.isNotBlank()) "$lunarShort·今日已清空" else "今日已清空"
    }

    val layoutRes = if (isShortCard) R.layout.widget_today_medium else R.layout.widget_today_standard
    return RemoteViews(context.packageName, layoutRes).apply {
        setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
        setInt(R.id.today_header_divider, "setBackgroundColor", theme.divider)

        setTextViewText(R.id.today_title, solarHeader)
        setTextColor(R.id.today_title, theme.textPrimary)
        setTextViewTextSize(
            R.id.today_title,
            TypedValue.COMPLEX_UNIT_DIP,
            (if (isShortCard) 16.5f else 19.5f) * textScale,
        )
        setTextViewText(R.id.today_subtitle, subtitleLine)
        setTextColor(
            R.id.today_subtitle,
            if (needsAttentionCount > 0) theme.danger else theme.textTertiary,
        )
        setTextViewTextSize(
            R.id.today_subtitle,
            TypedValue.COMPLEX_UNIT_DIP,
            (if (isShortCard) 11.5f else 12.5f) * textScale,
        )

        setOnClickPendingIntent(R.id.today_header_click, openTodayPi)
        setInt(R.id.today_add_btn, "setBackgroundResource", theme.circleAccentSoftBg)
        setOnClickPendingIntent(R.id.today_add_btn, openQuickAddPi)
        if (dnd.active) {
            setViewVisibility(R.id.today_dnd_btn, View.VISIBLE)
            setInt(R.id.today_dnd_btn, "setBackgroundResource", theme.circleMutedBg)
            setOnClickPendingIntent(R.id.today_dnd_btn, openDndPi)
        } else {
            setViewVisibility(R.id.today_dnd_btn, View.GONE)
        }

        if (hasDndDangerBanner) {
            setViewVisibility(R.id.today_dnd_banner, View.VISIBLE)
            setInt(R.id.today_dnd_banner, "setBackgroundResource", theme.pillDangerSoftBg)
            setTextColor(R.id.today_dnd_banner, theme.danger)
            setTextViewText(
                R.id.today_dnd_banner,
                if (dnd.isAlarmStreamMuted) "⚠闹钟音量为0 · 强提醒无声 ›" else "⚠勿扰拦截闹钟 · 强提醒无声 ›",
            )
            setOnClickPendingIntent(R.id.today_dnd_banner, openDndPi)
        } else {
            setViewVisibility(R.id.today_dnd_banner, View.GONE)
        }

        if (renderedSlots.isEmpty()) {
            setViewVisibility(R.id.today_list_wrap, View.GONE)
            setViewVisibility(R.id.today_footer_row, View.GONE)
            setViewVisibility(R.id.today_empty_wrap, View.VISIBLE)
            setTextViewText(
                R.id.today_empty_title,
                if (snapshot.todayCompleted.isNotEmpty()) "今日已完成${snapshot.todayCompleted.size}项" else "今天没有待办",
            )
            setTextColor(R.id.today_empty_title, theme.textPrimary)
            setTextViewTextSize(R.id.today_empty_title, TypedValue.COMPLEX_UNIT_DIP, 16f * textScale)

            val nextUpcoming = snapshot.tomorrowFirstItem
            if (nextUpcoming != null) {
                val dueMs = nextUpcoming.occurrence.snoozeUntilMs ?: nextUpcoming.occurrence.scheduledAtMs
                val whenLabel = dueMs?.let { ReminderPresentation.formatRelativeDateTime(it, nowMs, zoneId) }.orEmpty()
                setViewVisibility(R.id.today_empty_next, View.VISIBLE)
                setInt(R.id.today_empty_next, "setBackgroundResource", theme.pillMutedBg)
                setTextColor(R.id.today_empty_next, theme.textSecondary)
                setTextViewText(
                    R.id.today_empty_next,
                    "下一项：${if (whenLabel.isNotBlank()) "$whenLabel " else ""}${nextUpcoming.task.title}",
                )
            } else {
                setViewVisibility(R.id.today_empty_next, View.GONE)
            }
            setInt(R.id.today_empty_add, "setBackgroundResource", theme.pillAccentSoftBg)
            setTextColor(R.id.today_empty_add, theme.accent)
            setOnClickPendingIntent(R.id.today_empty_wrap, openTodayPi)
            setOnClickPendingIntent(R.id.today_empty_add, openQuickAddPi)
        } else {
            setViewVisibility(R.id.today_empty_wrap, View.GONE)
            setViewVisibility(R.id.today_list_wrap, View.VISIBLE)

            TODAY_ROW_SLOTS.forEachIndexed { idx, ids ->
                val slot = renderedSlots.getOrNull(idx)
                if (slot == null) {
                    setViewVisibility(ids.boxId, View.GONE)
                    return@forEachIndexed
                }

                setViewVisibility(ids.boxId, View.VISIBLE)
                bindTodayTaskRow(
                    rv = this,
                    context = context,
                    ids = ids,
                    item = slot.item,
                    nowMs = nowMs,
                    zoneId = zoneId,
                    isCompleted = slot.isCompletedSection || slot.item.occurrence.id in pendingDoneIds,
                    timerStartedAtMs = snapshot.timerStartedAtMap[slot.item.occurrence.id],
                    isShortCard = isShortCard,
                    theme = theme,
                    textScale = textScale,
                )
            }

            // Scheme A Dual Footer: left completed count, right crisp blue action
            setViewVisibility(R.id.today_footer_row, View.VISIBLE)
            val leftText = if (snapshot.todayCompleted.isNotEmpty()) {
                "已完成 ${snapshot.todayCompleted.size} 项"
            } else {
                ""
            }
            setTextViewText(R.id.today_footer_left, leftText)
            setTextColor(R.id.today_footer_left, theme.textTertiary)
            setTextViewTextSize(
                R.id.today_footer_left,
                TypedValue.COMPLEX_UNIT_DIP,
                (if (isShortCard) 12f else 12.5f) * textScale,
            )

            val rightText = if (hiddenActionableCount > 0) "还有${hiddenActionableCount}项 ›" else "全部 ›"
            setTextViewText(R.id.today_footer_right, rightText)
            setTextColor(R.id.today_footer_right, theme.accent)
            setTextViewTextSize(
                R.id.today_footer_right,
                TypedValue.COMPLEX_UNIT_DIP,
                (if (isShortCard) 12.5f else 13f) * textScale,
            )
            setOnClickPendingIntent(R.id.today_footer_row, openTodayPi)
        }
    }
}

private fun bindTodayTaskRow(
    rv: RemoteViews,
    context: Context,
    ids: RowViewIds,
    item: OccurrenceWithTask,
    nowMs: Long,
    zoneId: ZoneId,
    isCompleted: Boolean,
    timerStartedAtMs: Long?,
    isShortCard: Boolean,
    theme: WidgetThemeSpec,
    textScale: Float,
) {
    val rowModel = TaskRowModel.from(
        item = item,
        nowMs = nowMs,
        zone = zoneId,
        timerStartedAtMs = timerStartedAtMs,
    )
    val presentation = rowModel.presentation
    val isDelivered = !isCompleted && presentation.kind == PresentationKind.DELIVERED
    val isRowDanger = presentation.accent == PresentationAccent.DANGER
    val isRowWarning = presentation.accent == PresentationAccent.WARNING || presentation.kind == PresentationKind.NAGGING
    val isStrongAlarm = !isCompleted &&
        item.task.ackMode == AckMode.ALARM &&
        presentation.kind != PresentationKind.TIMER_RUNNING

    // Scheme B breathable list: regular rows stay clean/transparent; highlight active timer & strong alarm/urgent only
    val rowBg = when {
        isCompleted -> 0
        isRowDanger || isStrongAlarm -> theme.pillDangerSoftBg
        isRowWarning -> theme.pillWarningSoftBg
        else -> 0
    }
    val timeColor = when {
        isCompleted -> theme.success
        isRowDanger || isStrongAlarm -> theme.danger
        isRowWarning -> theme.warningText
        else -> theme.textSecondary
    }
    val indicatorDrawable = when {
        isCompleted -> R.drawable.ic_widget_check_done
        rowModel.indicatorAccent == PresentationAccent.DANGER || isStrongAlarm -> R.drawable.ic_widget_circle_danger
        rowModel.indicatorAccent == PresentationAccent.WARNING -> R.drawable.ic_widget_circle_warning
        rowModel.indicatorAccent == PresentationAccent.ACCENT -> R.drawable.ic_widget_circle_accent
        else -> R.drawable.ic_widget_circle_accent
    }

    rv.setInt(ids.boxId, "setBackgroundResource", rowBg)
    rv.setImageViewResource(ids.checkId, indicatorDrawable)

    val rawTitle = item.task.title
    val displayTitle: CharSequence = if (isCompleted) {
        SpannableString(rawTitle).apply {
            setSpan(StrikethroughSpan(), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    } else {
        rawTitle
    }
    rv.setTextViewText(ids.titleId, displayTitle)
    rv.setTextColor(ids.titleId, if (isCompleted || isDelivered) theme.textSecondary else theme.textPrimary)
    rv.setTextViewTextSize(
        ids.titleId,
        TypedValue.COMPLEX_UNIT_DIP,
        (if (isShortCard) 15f else 15.5f) * textScale,
    )

    val dueMs = item.occurrence.snoozeUntilMs ?: item.occurrence.scheduledAtMs
    val rightLabel = when {
        isCompleted -> "已完成"
        presentation.chronometer != null -> formatStaticWidgetTimerLabel(
            dueMs = presentation.chronometer.baseEpochMs,
            nowMs = nowMs,
            isCountDown = presentation.chronometer.countDown,
            large = false,
        )
        presentation.kind == PresentationKind.UPCOMING && dueMs != null ->
            TodoFormatting.formatEpochTime(dueMs, zoneId)
        presentation.kind == PresentationKind.NAGGING -> {
            val maxCount = item.task.nagPolicy.maxCount
            val count = item.occurrence.nagCount.coerceAtLeast(1)
            if (maxCount > 0) "第$count/${maxCount}次" else "已催办"
        }
        presentation.kind == PresentationKind.SNOOZED && dueMs != null ->
            "推迟 ${TodoFormatting.formatEpochTime(dueMs, zoneId)}"
        presentation.kind == PresentationKind.ALARM_RINGING -> "响铃中"
        presentation.kind == PresentationKind.MISSED ->
            dueMs?.let { "错过 ${TodoFormatting.formatEpochTime(it, zoneId)}" } ?: "已错过"
        presentation.kind == PresentationKind.DELIVERED -> "已提醒"
        else -> dueMs?.let { TodoFormatting.formatEpochTime(it, zoneId) } ?: presentation.subtitle.take(8)
    }
    rv.setTextViewText(ids.timeId, rightLabel)
    rv.setTextColor(ids.timeId, timeColor)
    rv.setTextViewTextSize(
        ids.timeId,
        TypedValue.COMPLEX_UNIT_DIP,
        13.5f * textScale,
    )

    val detailPi = pendingActivity(
        context = context,
        requestCode = 6_220_000 + (NotificationIds.stableHashPositive(item.occurrence.id) % 50_000),
        intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://occurrence/${item.occurrence.id}"),
            context,
            MainActivity::class.java,
        ),
    )
    rv.setOnClickPendingIntent(ids.boxId, detailPi)
    if (!isCompleted) {
        val doneIntent = Intent(context, OccurrenceActionReceiver::class.java).apply {
            action = AlarmConstants.ACTION_OCCURRENCE_DONE
            data = Uri.parse("todoassistant://widget-done/${Uri.encode(item.occurrence.id)}")
            putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, item.occurrence.id)
            putExtra(AlarmConstants.EXTRA_TIMEZONE, item.task.timezone)
        }
        val donePi = PendingIntent.getBroadcast(
            context,
            6_280_000 + (NotificationIds.stableHashPositive(item.occurrence.id) % 50_000),
            doneIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        rv.setOnClickPendingIntent(ids.checkWrapId, donePi)
    } else {
        rv.setOnClickPendingIntent(ids.checkWrapId, detailPi)
    }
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
            if (large) "不足1分钟" else "<1分"
        } else {
            val totalMins = ((remMs + 59_999L) / 60_000L).toInt()
            val hours = totalMins / 60
            val mins = totalMins % 60
            when {
                hours > 0 && mins > 0 -> if (large) "剩${hours}小时${mins}分" else "剩${hours}h${mins}m"
                hours > 0 -> if (large) "剩${hours}小时" else "剩${hours}h"
                else -> if (large) "剩${mins}分钟" else "剩${mins}分"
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
                if (large) "已超时${hours}h${mins}m" else "超时${hours}h${mins}m"
            }
            else -> if (large) "已超时${totalMins}分钟" else "超时${totalMins}分"
        }
    }
}

@Composable
private fun TodayWidgetStaticPreview(themeMode: String) {
    val context = LocalContext.current
    val theme = WidgetThemeSpec.resolve(context, themeMode)
    val rv = RemoteViews(context.packageName, R.layout.widget_today_standard).apply {
        setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
        setTextViewText(R.id.today_title, "12月4日 周五")
        setTextColor(R.id.today_title, theme.textPrimary)
        setTextViewText(R.id.today_subtitle, "十月廿六 · 待处理2项")
        setTextColor(R.id.today_subtitle, theme.textSecondary)
        setViewVisibility(R.id.today_list_wrap, View.VISIBLE)
        setViewVisibility(R.id.today_empty_wrap, View.GONE)

        val stubRows = listOf(
            Triple("提交周报并同步进度", "15:00", R.drawable.ic_widget_circle_accent),
            Triple("洗衣服", "剩12分", R.drawable.ic_widget_circle_warning),
            Triple("入学答辩最终检查", "23:00", R.drawable.ic_widget_circle_danger),
        )
        stubRows.forEachIndexed { i, (t, tm, icon) ->
            val ids = TODAY_ROW_SLOTS[i]
            setViewVisibility(ids.boxId, View.VISIBLE)
            setInt(
                ids.boxId,
                "setBackgroundResource",
                when (i) {
                    1 -> theme.pillWarningSoftBg
                    2 -> theme.pillDangerSoftBg
                    else -> 0
                },
            )
            setImageViewResource(ids.checkId, icon)
            setTextViewText(ids.titleId, t)
            setTextColor(ids.titleId, theme.textPrimary)
            setTextViewText(ids.timeId, tm)
            setTextColor(
                ids.timeId,
                when (i) {
                    1 -> theme.warningText
                    2 -> theme.danger
                    else -> theme.textSecondary
                },
            )
        }
        setInt(R.id.today_header_divider, "setBackgroundColor", theme.divider)
        setInt(R.id.today_add_btn, "setBackgroundResource", theme.circleAccentSoftBg)
        setViewVisibility(R.id.today_footer_row, View.VISIBLE)
        setTextViewText(R.id.today_footer_left, "已完成 4 项")
        setTextColor(R.id.today_footer_left, theme.textTertiary)
        setTextViewText(R.id.today_footer_right, "全部 ›")
        setTextColor(R.id.today_footer_right, theme.accent)
    }
    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .cornerRadius(android.R.dimen.system_app_widget_background_radius),
    ) {
        AndroidRemoteViews(rv, modifier = GlanceModifier.fillMaxSize())
    }
}

private fun pendingActivity(context: Context, requestCode: Int, intent: Intent): PendingIntent {
    intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    return PendingIntent.getActivity(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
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
        val startedMs = System.currentTimeMillis()
        val encoded = TodayTasksWidget.encodePendingDone(occId, startedMs)

        runCatching {
            updateAppWidgetState(context, glanceId) { prefs ->
                val pruned = (prefs[TodayTasksWidget.PREF_PENDING_DONE] ?: emptySet())
                    .filterNot { it == occId || it.startsWith("$occId|") }
                    .toSet()
                prefs[TodayTasksWidget.PREF_PENDING_DONE] = pruned + encoded
                prefs.remove(TodayTasksWidget.PREF_ERROR_MESSAGE)
                prefs.remove(TodayTasksWidget.PREF_ERROR_TIMESTAMP_MS)
            }
            TodayTasksWidget().update(context, glanceId)
        }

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
            delay(500L)
            runCatching {
                updateAppWidgetState(context, glanceId) { prefs ->
                    val next = (prefs[TodayTasksWidget.PREF_PENDING_DONE] ?: emptySet())
                        .filterNot { it == occId || it.startsWith("$occId|") }
                        .toSet()
                    prefs[TodayTasksWidget.PREF_PENDING_DONE] = next
                }
            }
            entryPoint.widgetUpdater().updateAllWidgets()
            if (entryPoint.syncEngine().isPaired()) {
                withTimeoutOrNull(4_000L) {
                    entryPoint.syncEngine().syncNow("widget_done")
                }
            }
        }
    }

    companion object {
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
        private const val TAG = "TodoWidgets"
    }
}
