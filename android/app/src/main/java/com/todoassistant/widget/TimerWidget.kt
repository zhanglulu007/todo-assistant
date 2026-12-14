package com.todoassistant.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.UserManager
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
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.todoassistant.BuildConfig
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.TimerWidgetSnapshot
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.OccurrenceWithTask
import com.todoassistant.domain.Task
import com.todoassistant.domain.TimerEmojiGuesser
import com.todoassistant.reminder.AlarmConstants
import com.todoassistant.reminder.OccurrenceActionReceiver
import com.todoassistant.reminder.notify.NotificationIds
import com.todoassistant.ui.components.TodoFormatting
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import kotlin.math.roundToInt

internal data class TemplateTileModel(
    val task: Task,
    val emoji: String,
    val durationLabel: String,
)

/**
 * Glance Timer Widget backed by native XML RemoteViews (`SizeMode.Exact`) with unified typography,
 * single-row compact template cards matching the design mockup, smooth rounded ProgressBar, and
 * responsive layouts across 2×1 / 3×1 / 4×1 / 2×2 / 3×2 / 3×3 / 4×2.
 */
class TimerWidget : GlanceAppWidget() {

    override val stateDefinition = PreferencesGlanceStateDefinition

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val userUnlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!userUnlocked) {
            provideContent {
                GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                    val palette = TodoGlanceColors.paletteFor("system")
                    Box(
                        modifier = GlanceModifier
                            .fillMaxSize()
                            .appWidgetBackground()
                            .background(palette.surface)
                            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
                            .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "解锁后显示计时",
                            style = TextStyle(color = palette.textSecondary, fontSize = 12.sp),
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
        val appWidgetId = runCatching {
            GlanceAppWidgetManager(context).getAppWidgetId(id)
        }.getOrDefault(AppWidgetManager.INVALID_APPWIDGET_ID)

        val initialSnapshot = runCatching { repo.observeTimerWidgetSnapshot().first() }.getOrNull()
        val initialConfiguredIds = runCatching {
            prefsRepo.timerWidgetSelectedTemplateIdsFlow(appWidgetId).first()
        }.getOrDefault(emptyList())
        val initialThemeMode = prefsRepo.cachedThemeMode

        provideContent {
            val refreshTickMs by widgetUpdater.refreshTickFlow.collectAsState()
            val snapshotFlow = remember { repo.observeTimerWidgetSnapshot() }
            val configuredIdsFlow = remember(appWidgetId) { prefsRepo.timerWidgetSelectedTemplateIdsFlow(appWidgetId) }
            val themeModeFlow = remember { prefsRepo.themeModeFlow }

            val snapshot by snapshotFlow.collectAsState(initial = initialSnapshot)
            val configuredIds by configuredIdsFlow.collectAsState(initial = initialConfiguredIds)
            val themeMode by themeModeFlow.collectAsState(initial = initialThemeMode)

            val widgetPrefs = currentState<Preferences>()
            val nowMs = maxOf(
                snapshot?.generatedAtMs?.takeIf { it > 0L } ?: 0L,
                refreshTickMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
            val startingTs = widgetPrefs[PREF_STARTING_TS_MS] ?: 0L
            val startingLabel = if (startingTs > 0L && nowMs - startingTs <= STARTING_TTL_MS) {
                widgetPrefs[PREF_STARTING_LABEL]
            } else {
                null
            }

            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                val snap = snapshot ?: TimerWidgetSnapshot()
                TimerWidgetContent(
                    snapshot = snap,
                    configuredIds = configuredIds,
                    nowMs = nowMs,
                    startingLabel = startingLabel,
                    themeMode = themeMode,
                )
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                TimerWidgetStaticPreview(DevicePreferencesRepository.THEME_MODE_SYSTEM)
            }
        }
    }

    companion object {
        val PREF_STARTING_LABEL = stringPreferencesKey("timer_starting_label")
        val PREF_STARTING_TS_MS = longPreferencesKey("timer_starting_ts_ms")
        val PREF_ERROR_MESSAGE = stringPreferencesKey("timer_error_message")
        val PREF_ERROR_TS_MS = longPreferencesKey("timer_error_ts_ms")
        const val STARTING_TTL_MS = 3_000L

        internal fun formatDurationLabel(minutes: Int?): String =
            if (minutes != null && minutes > 0) "${minutes}分钟" else "未设置"

        internal fun formatCompactDuration(minutes: Int?): String =
            if (minutes != null && minutes > 0) "${minutes}分" else "未设置"
    }
}

@Composable
private fun TimerWidgetContent(
    snapshot: TimerWidgetSnapshot,
    configuredIds: List<String>,
    nowMs: Long,
    startingLabel: String?,
    themeMode: String,
) {
    val size = LocalSize.current
    val context = LocalContext.current
    val theme = WidgetThemeSpec.resolve(context, themeMode)
    val textScale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
    val widthDp = size.width.value
    val heightDp = size.height.value
    val isSingleRow = heightDp < 95f
    val isNarrow = widthDp < 195f
    val isTall = heightDp >= 195f
    val isCompactDial = heightDp < 168f || (isNarrow && heightDp < 180f)
    val zoneId = ZoneId.systemDefault()

    if (BuildConfig.DEBUG) {
        Log.d("TodoWidgetSize", "TimerWidget LocalSize=${widthDp}x${heightDp}dp")
    }

    val openTimerTabPi = timerPendingActivity(
        context = context,
        requestCode = 6_300_001,
        intent = Intent(Intent.ACTION_VIEW, Uri.parse("todoassistant://tab/timer"), context, MainActivity::class.java),
    )
    val openCustomTimerPi = timerPendingActivity(
        context = context,
        requestCode = 6_300_002,
        intent = Intent(context, QuickAddActivity::class.java).apply {
            putExtra(QuickAddActivity.EXTRA_INITIAL_MODE, QuickAddActivity.MODE_TIMER)
        },
    )

    val orderedModels = orderTemplateModelsForWidget(snapshot, configuredIds)
    val runningTaskIds = snapshot.activeTimers.map { it.task.id }.toSet()
    val primaryActive = snapshot.activeTimers.firstOrNull()

    val rv = when {
        isSingleRow -> buildTimerBarRemoteViews(
            context = context,
            primaryActive = primaryActive,
            templates = orderedModels,
            runningTaskIds = runningTaskIds,
            nowMs = nowMs,
            isNarrow = isNarrow,
            theme = theme,
            textScale = textScale,
            openTimerTabPi = openTimerTabPi,
            openCustomTimerPi = openCustomTimerPi,
        )
        primaryActive != null -> buildTimerActiveRemoteViews(
            context = context,
            primary = primaryActive,
            startedAtMs = snapshot.timerStartedAtMap[primaryActive.occurrence.id],
            extraCount = (snapshot.activeTimers.size - 1).coerceAtLeast(0),
            nowMs = nowMs,
            zoneId = zoneId,
            isNarrow = isNarrow,
            isTall = isTall,
            isCompactDial = isCompactDial,
            theme = theme,
            textScale = textScale,
            openTimerTabPi = openTimerTabPi,
            openCustomTimerPi = openCustomTimerPi,
        )
        else -> buildTimerIdleRemoteViews(
            context = context,
            templates = orderedModels,
            runningTaskIds = runningTaskIds,
            startingLabel = startingLabel,
            isNarrow = isNarrow,
            isCompactDial = isCompactDial,
            heightDp = heightDp,
            theme = theme,
            textScale = textScale,
            openTimerTabPi = openTimerTabPi,
            openCustomTimerPi = openCustomTimerPi,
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

private fun orderTemplateModelsForWidget(
    snapshot: TimerWidgetSnapshot,
    configuredIds: List<String>,
): List<TemplateTileModel> {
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
    return (configured + remaining).map { task ->
        val emoji = TimerEmojiGuesser.guess(task.title, snapshot.templateMeta[task.id]?.emoji)
        TemplateTileModel(
            task = task,
            emoji = emoji,
            durationLabel = TimerWidget.formatDurationLabel(task.timerMinutes),
        )
    }
}

private fun buildTimerBarRemoteViews(
    context: Context,
    primaryActive: OccurrenceWithTask?,
    templates: List<TemplateTileModel>,
    runningTaskIds: Set<String>,
    nowMs: Long,
    isNarrow: Boolean,
    theme: WidgetThemeSpec,
    textScale: Float,
    openTimerTabPi: PendingIntent,
    openCustomTimerPi: PendingIntent,
): RemoteViews {
    return RemoteViews(context.packageName, R.layout.widget_timer_bar).apply {
        if (primaryActive != null) {
            val dueMs = primaryActive.occurrence.snoozeUntilMs ?: primaryActive.occurrence.scheduledAtMs ?: nowMs
            val isOvertime = dueMs <= nowMs
            val extendMins = if (isOvertime) 5 else 10
            setInt(R.id.widget_root, "setBackgroundColor", if (isOvertime) theme.dangerCardColor else theme.surfaceColor)
            setViewVisibility(R.id.timer_bar_active, View.VISIBLE)
            setViewVisibility(R.id.timer_bar_idle, View.GONE)

            setInt(
                R.id.timer_bar_icon_wrap,
                "setBackgroundResource",
                if (isOvertime) R.drawable.notif_icon_bg_red else R.drawable.notif_icon_bg_orange,
            )
            setImageViewResource(
                R.id.timer_bar_icon,
                if (isOvertime) R.drawable.ic_stat_alarm else R.drawable.ic_stat_timer,
            )
            setTextViewText(R.id.timer_bar_title, primaryActive.task.title)
            setTextColor(R.id.timer_bar_title, theme.textPrimary)
            setTextViewTextSize(R.id.timer_bar_title, TypedValue.COMPLEX_UNIT_DIP, 13f * textScale)

            setTextViewText(
                R.id.timer_bar_countdown,
                formatStaticWidgetTimerLabel(dueMs = dueMs, nowMs = nowMs, isCountDown = !isOvertime, large = false),
            )
            setTextColor(R.id.timer_bar_countdown, if (isOvertime) theme.danger else theme.warningText)
            setTextViewTextSize(R.id.timer_bar_countdown, TypedValue.COMPLEX_UNIT_DIP, 11.5f * textScale)
            setOnClickPendingIntent(R.id.timer_bar_text_wrap, openTimerTabPi)
            setOnClickPendingIntent(R.id.timer_bar_icon_wrap, openTimerTabPi)

            if (isNarrow) {
                setViewVisibility(R.id.timer_bar_extend, View.GONE)
            } else {
                setViewVisibility(R.id.timer_bar_extend, View.VISIBLE)
                setInt(R.id.timer_bar_extend, "setBackgroundResource", if (isOvertime) theme.pillElevatedBg else theme.pillMutedBg)
                setTextViewText(R.id.timer_bar_extend, "+${extendMins}分")
                setTextColor(R.id.timer_bar_extend, if (isOvertime) theme.danger else theme.textPrimary)
                setOnClickPendingIntent(
                    R.id.timer_bar_extend,
                    timerExtendPi(context, primaryActive.occurrence.id, primaryActive.task.timezone, extendMins),
                )
            }
            setInt(
                R.id.timer_bar_done,
                "setBackgroundResource",
                if (isOvertime) R.drawable.widget_btn_danger else R.drawable.widget_btn_accent,
            )
            setOnClickPendingIntent(
                R.id.timer_bar_done,
                timerDonePi(context, primaryActive.occurrence.id, primaryActive.task.timezone),
            )
        } else {
            setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
            setViewVisibility(R.id.timer_bar_active, View.GONE)
            setViewVisibility(R.id.timer_bar_idle, View.VISIBLE)

            val tpl1 = templates.getOrNull(0)
            val tpl2 = if (!isNarrow) templates.getOrNull(1) else null
            if (tpl1 != null) {
                setViewVisibility(R.id.timer_bar_tpl1, View.VISIBLE)
                setInt(R.id.timer_bar_tpl1, "setBackgroundResource", theme.pillMutedBg)
                setTextColor(R.id.timer_bar_tpl1, theme.textPrimary)
                setTextViewText(R.id.timer_bar_tpl1, "${tpl1.task.title} · ${TimerWidget.formatCompactDuration(tpl1.task.timerMinutes)}")
                setOnClickPendingIntent(
                    R.id.timer_bar_tpl1,
                    if (tpl1.task.id in runningTaskIds) openTimerTabPi else timerStartTemplatePi(context, tpl1.task.id),
                )
            } else {
                setViewVisibility(R.id.timer_bar_tpl1, View.GONE)
            }
            if (tpl2 != null) {
                setViewVisibility(R.id.timer_bar_tpl2, View.VISIBLE)
                setInt(R.id.timer_bar_tpl2, "setBackgroundResource", theme.pillMutedBg)
                setTextColor(R.id.timer_bar_tpl2, theme.textPrimary)
                setTextViewText(R.id.timer_bar_tpl2, "${tpl2.task.title} · ${TimerWidget.formatCompactDuration(tpl2.task.timerMinutes)}")
                setOnClickPendingIntent(
                    R.id.timer_bar_tpl2,
                    if (tpl2.task.id in runningTaskIds) openTimerTabPi else timerStartTemplatePi(context, tpl2.task.id),
                )
            } else {
                setViewVisibility(R.id.timer_bar_tpl2, View.GONE)
            }
            setInt(R.id.timer_bar_custom, "setBackgroundResource", theme.pillWarningSoftBg)
            setTextColor(R.id.timer_bar_custom, theme.warningText)
            setOnClickPendingIntent(R.id.timer_bar_custom, openCustomTimerPi)
        }
    }
}

private fun formatRingDialPair(
    dueMs: Long,
    nowMs: Long,
    isOvertime: Boolean,
): Pair<String, String> {
    return if (!isOvertime) {
        val remMs = (dueMs - nowMs).coerceAtLeast(0L)
        if (remMs < 60_000L) {
            "<1" to "剩分钟"
        } else {
            val totalMins = ((remMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            totalMins.toString() to "剩分钟"
        }
    } else {
        val overMs = (nowMs - dueMs).coerceAtLeast(0L)
        val totalMins = (overMs / 60_000L).toInt()
        if (totalMins <= 0) {
            "到点" to "待确认"
        } else {
            "+$totalMins" to "超时分"
        }
    }
}

private fun buildTimerActiveRemoteViews(
    context: Context,
    primary: OccurrenceWithTask,
    startedAtMs: Long?,
    extraCount: Int,
    nowMs: Long,
    zoneId: ZoneId,
    isNarrow: Boolean,
    isTall: Boolean,
    isCompactDial: Boolean,
    theme: WidgetThemeSpec,
    textScale: Float,
    openTimerTabPi: PendingIntent,
    openCustomTimerPi: PendingIntent,
): RemoteViews {
    val dueMs = primary.occurrence.snoozeUntilMs ?: primary.occurrence.scheduledAtMs ?: nowMs
    val isOvertime = dueMs <= nowMs
    val endTimeLabel = TodoFormatting.formatEpochTime(dueMs, zoneId)
    val nominalTotalMs = ((primary.task.timerMinutes ?: 1).coerceAtLeast(1) * 60_000L)
    val spanMs = if (startedAtMs != null && dueMs > startedAtMs) {
        (dueMs - startedAtMs).coerceAtLeast(nominalTotalMs)
    } else {
        nominalTotalMs
    }.toFloat()
    val progressFraction = if (isOvertime) {
        1.0f
    } else {
        val rem = (dueMs - nowMs).coerceAtLeast(0L).toFloat()
        (1f - (rem / spanMs)).coerceIn(0.06f, 0.98f)
    }
    val extendMins = if (isOvertime) 5 else 10
    val (dialNum, dialUnit) = formatRingDialPair(dueMs = dueMs, nowMs = nowMs, isOvertime = isOvertime)
    val accentColor = if (isOvertime) theme.danger else theme.warningText
    val dotDrawable = if (isOvertime) R.drawable.widget_dot_red else R.drawable.widget_dot_orange
    val ringBitmap = TimerDialBitmapRenderer.renderRing(
        sizePx = if (isNarrow) 240 else 280,
        progressFraction = progressFraction,
        isOvertime = isOvertime,
        isDark = theme.isDark,
        isIdle = false,
    )
    val extendPi = timerExtendPi(context, primary.occurrence.id, primary.task.timezone, extendMins)
    val donePi = timerDonePi(context, primary.occurrence.id, primary.task.timezone)
    val doneBg = if (isOvertime) R.drawable.widget_capsule_danger else theme.capsuleContrastBg
    val doneTextColor = if (isOvertime) theme.onAccent else theme.onContrast
    val extendBg = if (isOvertime) theme.pillElevatedBg else theme.capsuleMutedBg
    val extendTextColor = if (isOvertime) theme.danger else theme.textPrimary

    return RemoteViews(context.packageName, R.layout.widget_timer_active).apply {
        setInt(R.id.widget_root, "setBackgroundColor", if (isOvertime) theme.dangerCardColor else theme.surfaceColor)

        if (isNarrow) {
            setViewVisibility(R.id.timer_active_compact, View.VISIBLE)
            setViewVisibility(R.id.timer_active_wide, View.GONE)

            setImageViewResource(R.id.timer_active_dot, dotDrawable)
            setTextViewText(R.id.timer_active_title, primary.task.title)
            setTextColor(R.id.timer_active_title, theme.textPrimary)
            setTextViewTextSize(R.id.timer_active_title, TypedValue.COMPLEX_UNIT_DIP, 13.5f * textScale)

            val endBadge = when {
                isOvertime -> "已超时"
                extraCount > 0 -> "+${extraCount}个"
                else -> "至$endTimeLabel"
            }
            setTextViewText(R.id.timer_active_end, endBadge)
            setTextColor(R.id.timer_active_end, accentColor)
            setTextViewTextSize(R.id.timer_active_end, TypedValue.COMPLEX_UNIT_DIP, 11f * textScale)

            setImageViewBitmap(R.id.timer_active_dial_ring, ringBitmap)
            setTextViewText(R.id.timer_active_dial_num, dialNum)
            setTextColor(R.id.timer_active_dial_num, accentColor)
            val numSp = when {
                dialNum.length >= 3 && isCompactDial -> 17.5f
                dialNum.length >= 3 -> 20f
                isCompactDial -> 21f
                else -> 24f
            }
            setTextViewTextSize(R.id.timer_active_dial_num, TypedValue.COMPLEX_UNIT_DIP, numSp * textScale)
            setTextViewText(R.id.timer_active_dial_unit, dialUnit)
            setTextColor(R.id.timer_active_dial_unit, accentColor)
            setTextViewTextSize(
                R.id.timer_active_dial_unit,
                TypedValue.COMPLEX_UNIT_DIP,
                (if (isCompactDial) 9.5f else 10f) * textScale,
            )

            setTextViewText(R.id.timer_btn_extend, "+${extendMins}分")
            setTextColor(R.id.timer_btn_extend, extendTextColor)
            setInt(R.id.timer_btn_extend, "setBackgroundResource", extendBg)
            setTextViewTextSize(R.id.timer_btn_extend, TypedValue.COMPLEX_UNIT_DIP, 12f * textScale)

            setInt(R.id.timer_btn_done, "setBackgroundResource", doneBg)
            setTextColor(R.id.timer_btn_done, doneTextColor)
            setTextViewTextSize(R.id.timer_btn_done, TypedValue.COMPLEX_UNIT_DIP, 12f * textScale)

            setOnClickPendingIntent(R.id.timer_active_header, openTimerTabPi)
            setOnClickPendingIntent(R.id.timer_active_body, openTimerTabPi)
            setOnClickPendingIntent(R.id.timer_btn_extend, extendPi)
            setOnClickPendingIntent(R.id.timer_btn_done, donePi)
        } else {
            setViewVisibility(R.id.timer_active_compact, View.GONE)
            setViewVisibility(R.id.timer_active_wide, View.VISIBLE)

            setImageViewBitmap(R.id.timer_wide_dial_ring, ringBitmap)
            setTextViewText(R.id.timer_wide_dial_num, dialNum)
            setTextColor(R.id.timer_wide_dial_num, accentColor)
            val numSp = if (dialNum.length >= 3) 21.5f else 26f
            setTextViewTextSize(R.id.timer_wide_dial_num, TypedValue.COMPLEX_UNIT_DIP, numSp * textScale)
            setTextViewText(R.id.timer_wide_dial_unit, dialUnit)
            setTextColor(R.id.timer_wide_dial_unit, accentColor)
            setTextViewTextSize(R.id.timer_wide_dial_unit, TypedValue.COMPLEX_UNIT_DIP, 10.5f * textScale)

            setImageViewResource(R.id.timer_wide_dot, dotDrawable)
            setTextViewText(R.id.timer_wide_title, primary.task.title)
            setTextColor(R.id.timer_wide_title, theme.textPrimary)
            setTextViewTextSize(R.id.timer_wide_title, TypedValue.COMPLEX_UNIT_DIP, 16f * textScale)

            val subText = when {
                isOvertime -> "原定 $endTimeLabel · 已超时"
                extraCount > 0 -> "至 $endTimeLabel 结束 · 另有${extraCount}个"
                else -> "至 $endTimeLabel 结束"
            }
            setTextViewText(R.id.timer_wide_subtitle, subText)
            setTextColor(R.id.timer_wide_subtitle, if (isOvertime) theme.danger else theme.textSecondary)
            setTextViewTextSize(R.id.timer_wide_subtitle, TypedValue.COMPLEX_UNIT_DIP, 12.5f * textScale)

            setTextViewText(R.id.timer_wide_btn_extend, "+${extendMins}分")
            setTextColor(R.id.timer_wide_btn_extend, extendTextColor)
            setInt(R.id.timer_wide_btn_extend, "setBackgroundResource", extendBg)
            setTextViewTextSize(R.id.timer_wide_btn_extend, TypedValue.COMPLEX_UNIT_DIP, 12.5f * textScale)

            setInt(R.id.timer_wide_btn_done, "setBackgroundResource", doneBg)
            setTextColor(R.id.timer_wide_btn_done, doneTextColor)
            setTextViewTextSize(R.id.timer_wide_btn_done, TypedValue.COMPLEX_UNIT_DIP, 12.5f * textScale)

            setOnClickPendingIntent(R.id.timer_wide_dial_click, openTimerTabPi)
            setOnClickPendingIntent(R.id.timer_wide_meta_click, openTimerTabPi)
            setOnClickPendingIntent(R.id.timer_wide_btn_extend, extendPi)
            setOnClickPendingIntent(R.id.timer_wide_btn_done, donePi)
        }
    }
}

private fun buildTimerIdleRemoteViews(
    context: Context,
    templates: List<TemplateTileModel>,
    runningTaskIds: Set<String>,
    startingLabel: String?,
    isNarrow: Boolean,
    isCompactDial: Boolean,
    heightDp: Float,
    theme: WidgetThemeSpec,
    textScale: Float,
    openTimerTabPi: PendingIntent,
    openCustomTimerPi: PendingIntent,
): RemoteViews {
    val showQuickChips = templates.size <= 1 || heightDp >= 195f

    return RemoteViews(context.packageName, R.layout.widget_timer_idle).apply {
        setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
        val headerTitle = when {
            !startingLabel.isNullOrBlank() -> "正在启动 $startingLabel…"
            templates.size == 1 -> templates.first().task.title
            else -> "快捷计时"
        }
        setTextViewText(R.id.timer_idle_title, headerTitle)
        setTextColor(
            R.id.timer_idle_title,
            if (!startingLabel.isNullOrBlank()) theme.warningText else theme.textPrimary,
        )
        setTextViewTextSize(
            R.id.timer_idle_title,
            TypedValue.COMPLEX_UNIT_DIP,
            (if (isNarrow) 13.5f else 14.5f) * textScale,
        )

        setInt(R.id.timer_idle_add_circle, "setBackgroundResource", theme.circleMutedBg)
        setImageViewResource(R.id.timer_idle_add_icon, theme.plusNeutralIconRes)
        setOnClickPendingIntent(R.id.timer_idle_header, openTimerTabPi)
        setOnClickPendingIntent(R.id.timer_idle_add_circle, openCustomTimerPi)

        // Reset mutually-exclusive body modes
        setViewVisibility(R.id.timer_idle_dial_wrap, View.GONE)
        setViewVisibility(R.id.timer_idle_pair_wide, View.GONE)
        setViewVisibility(R.id.timer_idle_pair_narrow, View.GONE)
        setViewVisibility(R.id.timer_idle_grid, View.GONE)

        when {
            templates.size <= 1 -> {
                setViewVisibility(R.id.timer_idle_dial_wrap, View.VISIBLE)
                val ringBitmap = TimerDialBitmapRenderer.renderRing(
                    sizePx = 260,
                    progressFraction = if (templates.isEmpty()) 0.35f else 0.75f,
                    isOvertime = false,
                    isDark = theme.isDark,
                    isIdle = true,
                )
                setImageViewBitmap(R.id.timer_dial_ring, ringBitmap)
                val model = templates.firstOrNull()
                if (model != null) {
                    val mins = model.task.timerMinutes
                    val numText = if (mins != null && mins > 0) mins.toString() else "--"
                    setTextViewText(R.id.timer_dial_num, numText)
                    setTextColor(R.id.timer_dial_num, theme.textPrimary)
                    val dialNumDp = when {
                        numText.length >= 3 && isCompactDial -> 18.5f
                        numText.length >= 3 -> 22.5f
                        isCompactDial -> 22.5f
                        else -> 28f
                    }
                    setTextViewTextSize(
                        R.id.timer_dial_num,
                        TypedValue.COMPLEX_UNIT_DIP,
                        dialNumDp * textScale,
                    )
                    setTextViewText(R.id.timer_dial_unit, "分钟 ▸")
                    setTextColor(R.id.timer_dial_unit, theme.warningText)
                    setTextViewTextSize(
                        R.id.timer_dial_unit,
                        TypedValue.COMPLEX_UNIT_DIP,
                        (if (isCompactDial) 9.5f else 11f) * textScale,
                    )
                    val clickPi = if (model.task.id in runningTaskIds) {
                        openTimerTabPi
                    } else {
                        timerStartTemplatePi(context, model.task.id)
                    }
                    setOnClickPendingIntent(R.id.timer_dial_click, clickPi)
                } else {
                    setTextViewText(R.id.timer_dial_num, "+")
                    setTextColor(R.id.timer_dial_num, theme.warningText)
                    setTextViewTextSize(
                        R.id.timer_dial_num,
                        TypedValue.COMPLEX_UNIT_DIP,
                        (if (isCompactDial) 22.5f else 28f) * textScale,
                    )
                    setTextViewText(R.id.timer_dial_unit, "新建计时")
                    setTextColor(R.id.timer_dial_unit, theme.textSecondary)
                    setTextViewTextSize(
                        R.id.timer_dial_unit,
                        TypedValue.COMPLEX_UNIT_DIP,
                        (if (isCompactDial) 9.5f else 11f) * textScale,
                    )
                    setOnClickPendingIntent(R.id.timer_dial_click, openCustomTimerPi)
                }
            }

            templates.size == 2 && !isNarrow -> {
                setViewVisibility(R.id.timer_idle_pair_wide, View.VISIBLE)
                val ringBitmap = TimerDialBitmapRenderer.renderRing(
                    sizePx = 200,
                    progressFraction = 0.75f,
                    isOvertime = false,
                    isDark = theme.isDark,
                    isIdle = true,
                )
                val bindings = listOf(
                    DialTileBinding(
                        R.id.timer_tile1, R.id.timer_tile1_ring, R.id.timer_tile1_num,
                        R.id.timer_tile1_unit, R.id.timer_tile1_title,
                    ),
                    DialTileBinding(
                        R.id.timer_tile2, R.id.timer_tile2_ring, R.id.timer_tile2_num,
                        R.id.timer_tile2_unit, R.id.timer_tile2_title,
                    ),
                )
                bindings.forEachIndexed { idx, b ->
                    val model = templates[idx]
                    val mins = model.task.timerMinutes
                    val numText = if (mins != null && mins > 0) mins.toString() else "--"
                    setImageViewBitmap(b.ringId, ringBitmap)
                    setTextViewText(b.numId, numText)
                    setTextColor(b.numId, theme.textPrimary)
                    setTextViewTextSize(b.numId, TypedValue.COMPLEX_UNIT_DIP, (if (numText.length >= 3) 17.5f else 21f) * textScale)
                    setTextColor(b.unitId, theme.warningText)
                    setTextViewText(b.titleId, model.task.title)
                    setTextColor(b.titleId, theme.textPrimary)
                    setTextViewTextSize(b.titleId, TypedValue.COMPLEX_UNIT_DIP, 13f * textScale)
                    val clickPi = if (model.task.id in runningTaskIds) {
                        openTimerTabPi
                    } else {
                        timerStartTemplatePi(context, model.task.id)
                    }
                    setOnClickPendingIntent(b.containerId, clickPi)
                }
            }

            templates.size == 2 -> {
                setViewVisibility(R.id.timer_idle_pair_narrow, View.VISIBLE)
                val miniRing = TimerDialBitmapRenderer.renderRing(
                    sizePx = 112,
                    progressFraction = 0.75f,
                    isOvertime = false,
                    isDark = theme.isDark,
                    isIdle = true,
                )
                val rowBindings = listOf(
                    DialTileBinding(
                        R.id.timer_row1, R.id.timer_row1_ring, R.id.timer_row1_num,
                        R.id.timer_row1_dur, R.id.timer_row1_title,
                    ),
                    DialTileBinding(
                        R.id.timer_row2, R.id.timer_row2_ring, R.id.timer_row2_num,
                        R.id.timer_row2_dur, R.id.timer_row2_title,
                    ),
                )
                rowBindings.forEachIndexed { idx, b ->
                    val model = templates[idx]
                    val mins = model.task.timerMinutes
                    setInt(b.containerId, "setBackgroundResource", theme.pillMutedBg)
                    setImageViewBitmap(b.ringId, miniRing)
                    setTextViewText(b.numId, if (mins != null && mins > 0) "$mins" else "--")
                    setTextColor(b.numId, theme.textPrimary)
                    setTextViewText(b.titleId, model.task.title)
                    setTextColor(b.titleId, theme.textPrimary)
                    setTextViewTextSize(b.titleId, TypedValue.COMPLEX_UNIT_DIP, 13.5f * textScale)
                    setTextViewText(b.unitId, "${model.durationLabel} ▸")
                    setTextColor(b.unitId, theme.warningText)
                    setTextViewTextSize(b.unitId, TypedValue.COMPLEX_UNIT_DIP, 11f * textScale)
                    val clickPi = if (model.task.id in runningTaskIds) {
                        openTimerTabPi
                    } else {
                        timerStartTemplatePi(context, model.task.id)
                    }
                    setOnClickPendingIntent(b.containerId, clickPi)
                }
            }

            else -> {
                setViewVisibility(R.id.timer_idle_grid, View.VISIBLE)
                val gridCells = listOf(
                    Triple(R.id.timer_grid_1, R.id.timer_grid_1_title, R.id.timer_grid_1_dur),
                    Triple(R.id.timer_grid_2, R.id.timer_grid_2_title, R.id.timer_grid_2_dur),
                    Triple(R.id.timer_grid_3, R.id.timer_grid_3_title, R.id.timer_grid_3_dur),
                    Triple(R.id.timer_grid_4, R.id.timer_grid_4_title, R.id.timer_grid_4_dur),
                )
                gridCells.forEachIndexed { idx, (boxId, titleId, durId) ->
                    val model = templates.getOrNull(idx)
                    if (model == null) {
                        setInt(boxId, "setBackgroundResource", theme.pillMutedBg)
                        setTextViewText(titleId, "+ 自定义")
                        setTextColor(titleId, theme.warningText)
                        setTextViewTextSize(titleId, TypedValue.COMPLEX_UNIT_DIP, 13f * textScale)
                        setTextViewText(durId, "临时计时")
                        setTextColor(durId, theme.textSecondary)
                        setTextViewTextSize(durId, TypedValue.COMPLEX_UNIT_DIP, 11.5f * textScale)
                        setOnClickPendingIntent(boxId, openCustomTimerPi)
                    } else {
                        setInt(boxId, "setBackgroundResource", theme.pillMutedBg)
                        setTextViewText(titleId, model.task.title)
                        setTextColor(titleId, theme.textPrimary)
                        setTextViewTextSize(titleId, TypedValue.COMPLEX_UNIT_DIP, 13f * textScale)
                        setTextViewText(durId, model.durationLabel)
                        setTextColor(durId, theme.warningText)
                        setTextViewTextSize(durId, TypedValue.COMPLEX_UNIT_DIP, 12f * textScale)
                        val clickPi = if (model.task.id in runningTaskIds) {
                            openTimerTabPi
                        } else {
                            timerStartTemplatePi(context, model.task.id)
                        }
                        setOnClickPendingIntent(boxId, clickPi)
                    }
                }
            }
        }

        if (showQuickChips) {
            setViewVisibility(R.id.timer_quick_chips, View.VISIBLE)
            listOf(
                R.id.timer_chip_5 to 5,
                R.id.timer_chip_15 to 15,
                R.id.timer_chip_25 to 25,
            ).forEach { (chipId, mins) ->
                setInt(chipId, "setBackgroundResource", theme.pillMutedBg)
                setTextColor(chipId, theme.textPrimary)
                setTextViewTextSize(
                    chipId,
                    TypedValue.COMPLEX_UNIT_DIP,
                    (if (isCompactDial) 11f else 11.5f) * textScale,
                )
                setOnClickPendingIntent(chipId, timerStartAdhocPi(context, mins))
            }
        } else {
            setViewVisibility(R.id.timer_quick_chips, View.GONE)
        }
    }
}

private data class DialTileBinding(
    val containerId: Int,
    val ringId: Int,
    val numId: Int,
    val unitId: Int,
    val titleId: Int,
)

@Composable
private fun TimerWidgetStaticPreview(themeMode: String) {
    val context = LocalContext.current
    val theme = WidgetThemeSpec.resolve(context, themeMode)
    val ringBitmap = TimerDialBitmapRenderer.renderRing(
        sizePx = 220,
        progressFraction = 0.72f,
        isOvertime = false,
        isDark = theme.isDark,
        isIdle = false,
    )
    val rv = RemoteViews(context.packageName, R.layout.widget_timer_active).apply {
        setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
        setViewVisibility(R.id.timer_active_compact, View.VISIBLE)
        setViewVisibility(R.id.timer_active_wide, View.GONE)
        setTextViewText(R.id.timer_active_title, "洗衣服")
        setTextColor(R.id.timer_active_title, theme.textPrimary)
        setTextViewText(R.id.timer_active_end, "至19:22")
        setTextColor(R.id.timer_active_end, theme.warningText)
        setImageViewBitmap(R.id.timer_active_dial_ring, ringBitmap)
        setTextViewText(R.id.timer_active_dial_num, "12")
        setTextColor(R.id.timer_active_dial_num, theme.warningText)
        setTextViewText(R.id.timer_active_dial_unit, "剩分钟")
        setTextColor(R.id.timer_active_dial_unit, theme.warningText)
        setTextViewText(R.id.timer_btn_extend, "+10分")
        setTextColor(R.id.timer_btn_extend, theme.textPrimary)
        setInt(R.id.timer_btn_extend, "setBackgroundResource", theme.capsuleMutedBg)
        setInt(R.id.timer_btn_done, "setBackgroundResource", theme.capsuleContrastBg)
        setTextColor(R.id.timer_btn_done, theme.onContrast)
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

private fun timerPendingActivity(context: Context, requestCode: Int, intent: Intent): PendingIntent {
    intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    return PendingIntent.getActivity(
        context,
        requestCode,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

private fun timerStartTemplatePi(context: Context, taskId: String): PendingIntent {
    val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
        action = AlarmConstants.ACTION_WIDGET_START_TIMER
        data = Uri.parse("todoassistant://widget-start-timer/${Uri.encode(taskId)}")
        putExtra(AlarmConstants.EXTRA_TASK_ID, taskId)
    }
    return PendingIntent.getBroadcast(
        context,
        6_310_000 + (NotificationIds.stableHashPositive(taskId) % 50_000),
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

private fun timerStartAdhocPi(context: Context, minutes: Int): PendingIntent {
    val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
        action = AlarmConstants.ACTION_WIDGET_START_ADHOC_TIMER
        data = Uri.parse("todoassistant://widget-start-adhoc/$minutes")
        putExtra(AlarmConstants.EXTRA_MINUTES, minutes)
    }
    return PendingIntent.getBroadcast(
        context,
        6_360_000 + minutes,
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

private fun timerExtendPi(context: Context, occurrenceId: String, timezone: String, minutes: Int): PendingIntent {
    val act = if (minutes == 5) AlarmConstants.ACTION_TIMER_EXTEND_5M else AlarmConstants.ACTION_TIMER_EXTEND_10M
    val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
        action = act
        data = Uri.parse("todoassistant://widget-extend/$minutes/${Uri.encode(occurrenceId)}")
        putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
        putExtra(AlarmConstants.EXTRA_TIMEZONE, timezone)
    }
    return PendingIntent.getBroadcast(
        context,
        6_370_000 + minutes * 1000 + (NotificationIds.stableHashPositive(occurrenceId) % 900),
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

private fun timerDonePi(context: Context, occurrenceId: String, timezone: String): PendingIntent {
    val intent = Intent(context, OccurrenceActionReceiver::class.java).apply {
        action = AlarmConstants.ACTION_OCCURRENCE_DONE
        data = Uri.parse("todoassistant://widget-timer-done/${Uri.encode(occurrenceId)}")
        putExtra(AlarmConstants.EXTRA_OCCURRENCE_ID, occurrenceId)
        putExtra(AlarmConstants.EXTRA_TIMEZONE, timezone)
    }
    return PendingIntent.getBroadcast(
        context,
        6_390_000 + (NotificationIds.stableHashPositive(occurrenceId) % 50_000),
        intent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

// Keep Glance ActionCallback classes intact for binary/manifest compatibility
class StartTimerWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val taskId = parameters[KEY_TASK_ID] ?: return
        val entryPoint = EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
        runCatching {
            val started = entryPoint.todoRepository().startTimer(taskId, allowDuplicate = false)
            if (started != null) {
                entryPoint.timerNotifier().sync()
                entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
                entryPoint.widgetUpdater().updateAllWidgets()
                if (entryPoint.syncEngine().isPaired()) {
                    withTimeoutOrNull(4_000L) { entryPoint.syncEngine().syncNow("widget_start_timer") }
                }
            }
        }
    }

    companion object {
        val KEY_TASK_ID = ActionParameters.Key<String>("task_id")
        val KEY_TITLE = ActionParameters.Key<String>("task_title")
    }
}

class StartAdhocTimerWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val minutes = (parameters[KEY_MINUTES] ?: 15).coerceIn(1, 1440)
        val entryPoint = EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
        runCatching {
            val defaultAck = entryPoint.preferencesRepository().cachedTimerDefaultAckMode
            entryPoint.todoRepository().startAdhocTimer(title = "${minutes}分钟倒计时", minutes = minutes, ackMode = defaultAck)
            entryPoint.timerNotifier().sync()
            entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
            entryPoint.widgetUpdater().updateAllWidgets()
            if (entryPoint.syncEngine().isPaired()) {
                withTimeoutOrNull(4_000L) { entryPoint.syncEngine().syncNow("widget_start_adhoc_timer") }
            }
        }
    }

    companion object {
        val KEY_MINUTES = ActionParameters.Key<Int>("minutes")
    }
}

class SnoozeTimerWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val occId = parameters[KEY_OCCURRENCE_ID] ?: return
        val extendMinutes = (parameters[KEY_EXTEND_MINUTES] ?: 10).coerceIn(1, 120)
        val entryPoint = EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
        runCatching {
            entryPoint.todoRepository().extendMinutes(occId, extendMinutes)
            entryPoint.timerNotifier().sync()
            entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
            entryPoint.widgetUpdater().updateAllWidgets()
            if (entryPoint.syncEngine().isPaired()) {
                withTimeoutOrNull(4_000L) { entryPoint.syncEngine().syncNow("widget_extend_timer") }
            }
        }
    }

    companion object {
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
        val KEY_EXTEND_MINUTES = ActionParameters.Key<Int>("extend_minutes")
    }
}

class CompleteTimerWidgetAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val occId = parameters[KEY_OCCURRENCE_ID] ?: return
        val entryPoint = EntryPointAccessors.fromApplication(context.applicationContext, WidgetEntryPoint::class.java)
        runCatching {
            if (entryPoint.todoRepository().markDone(occId) != null) {
                entryPoint.timerNotifier().sync()
                entryPoint.dailyMaintenanceScheduler().scheduleNextWidgetBoundary()
                entryPoint.widgetUpdater().updateAllWidgets()
                if (entryPoint.syncEngine().isPaired()) {
                    withTimeoutOrNull(4_000L) { entryPoint.syncEngine().syncNow("widget_timer_done") }
                }
            }
        }
    }

    companion object {
        val KEY_OCCURRENCE_ID = ActionParameters.Key<String>("occurrence_id")
    }
}
