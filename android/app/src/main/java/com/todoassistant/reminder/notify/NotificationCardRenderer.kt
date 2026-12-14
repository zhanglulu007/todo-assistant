package com.todoassistant.reminder.notify

import android.app.PendingIntent
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import com.todoassistant.R
import com.todoassistant.widget.WidgetThemeSpec

enum class NotifCardTheme(
    @DrawableRes val iconBgRes: Int,
    @DrawableRes val tagBgRes: Int,
    @ColorRes val tagTextColorRes: Int,
    @ColorRes val accentTextColorRes: Int,
) {
    ORANGE(
        iconBgRes = R.drawable.notif_icon_bg_orange,
        tagBgRes = R.drawable.notif_tag_orange,
        tagTextColorRes = R.color.notif_accent_orange_text,
        accentTextColorRes = R.color.notif_accent_orange_text,
    ),
    RED(
        iconBgRes = R.drawable.notif_icon_bg_red,
        tagBgRes = R.drawable.notif_tag_red,
        tagTextColorRes = R.color.notif_accent_red_text,
        accentTextColorRes = R.color.notif_accent_red_text,
    ),
    BLUE(
        iconBgRes = R.drawable.notif_icon_bg_blue,
        tagBgRes = R.drawable.notif_tag_blue,
        tagTextColorRes = R.color.notif_accent_blue_text,
        accentTextColorRes = R.color.notif_accent_blue_text,
    ),
    INDIGO(
        iconBgRes = R.drawable.notif_icon_bg_indigo,
        tagBgRes = R.drawable.notif_tag_indigo,
        tagTextColorRes = R.color.notif_accent_indigo_text,
        accentTextColorRes = R.color.notif_accent_indigo_text,
    ),
    GREEN(
        iconBgRes = R.drawable.notif_icon_bg_green,
        tagBgRes = R.drawable.notif_tag_green,
        tagTextColorRes = R.color.notif_accent_green_text,
        accentTextColorRes = R.color.notif_accent_green_text,
    ),
    GRAY(
        iconBgRes = R.drawable.notif_icon_bg_gray,
        tagBgRes = R.drawable.notif_tag_gray,
        tagTextColorRes = R.color.notif_accent_gray_text,
        accentTextColorRes = R.color.notif_accent_gray_text,
    ),
}

enum class NotifButtonStyle(
    @DrawableRes val bgRes: Int,
    @ColorRes val textColorRes: Int,
) {
    PRIMARY_BLUE(R.drawable.notif_btn_primary_blue, R.color.widget_on_accent),
    PRIMARY_RED(R.drawable.notif_btn_primary_red, R.color.widget_on_accent),
    SECONDARY(R.drawable.notif_btn_secondary, R.color.notif_btn_secondary_text),
}

data class NotifCardAction(
    val label: String,
    val pendingIntent: PendingIntent,
    val style: NotifButtonStyle,
)

data class NotificationCardViews(
    val collapsed: RemoteViews,
    val expanded: RemoteViews,
)

/**
 * Renders rich HyperOS-native custom notification shade cards ([RemoteViews]) combining:
 * - Scheme A top zone: 38dp circular semantic icon + punchy 17dp title / 13dp subtitle + 26.5dp live Chronometer or status pill.
 * - Scheme B button geometry: tall 42dp full-width full-capsule pills with 14.5dp bold labels.
 * - Scheme A button palette: vibrant blue/red primary CTA beside frosted translucent secondary pill.
 */
object NotificationCardRenderer {

    fun applyCustomCard(
        builder: NotificationCompat.Builder,
        cards: NotificationCardViews,
        enableHeadsUp: Boolean = false,
    ): NotificationCompat.Builder {
        builder
            .setCustomContentView(cards.expanded)
            .setCustomBigContentView(cards.expanded)
            .addExtras(
                Bundle().apply {
                    putBoolean("miui.customHeight", true)
                },
            )
        if (enableHeadsUp) {
            builder.setCustomHeadsUpContentView(cards.expanded)
        }
        return builder
    }

    /**
     * Normalizes button copy: keeps full "+10 分钟" / "+5 分钟" on spacious 2-button cards,
     * and tightens to "+10分" / "+5分" on 3-button cards so text never clips.
     */
    fun formatActionLabel(rawLabel: String, totalButtons: Int): String {
        val compact = rawLabel.replace(" ", "")
        return if (totalButtons <= 2) {
            when {
                compact.startsWith("+") && compact.endsWith("分钟") ->
                    compact.removeSuffix("分钟") + " 分钟"
                compact.startsWith("+") && compact.endsWith("分") ->
                    compact.removeSuffix("分") + " 分钟"
                compact.endsWith("分钟后") && compact.removeSuffix("分钟后").all { it.isDigit() } ->
                    "+${compact.removeSuffix("分钟后")} 分钟"
                else -> compact
            }
        } else {
            when {
                compact.startsWith("+") && compact.endsWith("分钟") ->
                    compact.removeSuffix("钟")
                compact.endsWith("分钟后") && compact.removeSuffix("分钟后").all { it.isDigit() } ->
                    "+${compact.removeSuffix("分钟后")}分"
                else -> compact
            }
        }
    }

    fun orderSecondaryThenPrimary(actions: List<NotifCardAction>): List<NotifCardAction> {
        val secondary = actions.filter { it.style == NotifButtonStyle.SECONDARY }
        val primary = actions.filter { it.style != NotifButtonStyle.SECONDARY }
        return secondary + primary
    }

    fun buildTimerCard(
        context: Context,
        title: String,
        headerText: String,
        subtitle: String,
        badgeText: String,
        dueAtMs: Long,
        nowMs: Long,
        isOvertime: Boolean,
        progressPermille: Int,
        actions: List<NotifCardAction>,
    ): NotificationCardViews {
        val pkg = context.packageName
        val scale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
        val chronoColorRes = if (isOvertime) R.color.notif_timer_chrono_red else R.color.notif_timer_chrono_blue
        val heroBmp = if (isOvertime) {
            NotificationIconCache.redAlarmSquircleBitmap(context, sizeDp = 44)
        } else {
            NotificationIconCache.glassAppSquircleBitmap(context, sizeDp = 44)
        }
        val compactBmp = if (isOvertime) {
            NotificationIconCache.redAlarmSquircleBitmap(context, sizeDp = 36)
        } else {
            NotificationIconCache.glassAppSquircleBitmap(context, sizeDp = 36)
        }
        val baseElapsed = SystemClock.elapsedRealtime() + (dueAtMs - nowMs)
        val clampedProgress = progressPermille.coerceIn(0, 1000)
        val orderedActions = orderSecondaryThenPrimary(actions).take(2)

        val collapsed = RemoteViews(pkg, R.layout.notif_timer_collapsed).apply {
            setImageViewBitmap(R.id.notif_hero_icon, compactBmp)
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_subtitle, subtitle)
            setColor(R.id.notif_chronometer, "setTextColor", chronoColorRes)
            setChronometerCountDown(R.id.notif_chronometer, !isOvertime)
            setChronometer(R.id.notif_chronometer, baseElapsed, if (isOvertime) "+%s" else null, true)
        }

        val expanded = RemoteViews(pkg, R.layout.notif_timer_expanded).apply {
            setImageViewBitmap(R.id.notif_hero_icon, heroBmp)

            setTextViewText(R.id.notif_title, title)
            setTextViewTextSize(R.id.notif_title, TypedValue.COMPLEX_UNIT_DIP, 21f * scale)
            setTextViewText(R.id.notif_subtitle, subtitle)
            setTextViewTextSize(R.id.notif_subtitle, TypedValue.COMPLEX_UNIT_DIP, 13f * scale)

            setColor(R.id.notif_chronometer, "setTextColor", chronoColorRes)
            setTextViewTextSize(R.id.notif_chronometer, TypedValue.COMPLEX_UNIT_DIP, 31f * scale)
            setChronometerCountDown(R.id.notif_chronometer, !isOvertime)
            setChronometer(R.id.notif_chronometer, baseElapsed, if (isOvertime) "+%s" else null, true)

            if (isOvertime) {
                setViewVisibility(R.id.notif_progress_blue, View.GONE)
                setViewVisibility(R.id.notif_progress_red, View.VISIBLE)
                setProgressBar(R.id.notif_progress_red, 1000, 1000, false)
            } else {
                setViewVisibility(R.id.notif_progress_red, View.GONE)
                setViewVisibility(R.id.notif_progress_blue, View.VISIBLE)
                setProgressBar(R.id.notif_progress_blue, 1000, clampedProgress, false)
            }

            bindButtons(
                rv = this,
                buttonIds = intArrayOf(R.id.notif_btn_1, R.id.notif_btn_2),
                actions = orderedActions,
                scale = scale,
            )
        }

        return NotificationCardViews(collapsed = collapsed, expanded = expanded)
    }

    fun buildReminderCard(
        context: Context,
        theme: NotifCardTheme,
        @DrawableRes iconRes: Int,
        headerText: String,
        badgeText: String?,
        title: String,
        body: String,
        actions: List<NotifCardAction>,
    ): NotificationCardViews {
        val pkg = context.packageName
        val scale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
        val singleLineSub = body.replace('\n', ' ').trim()
        val orderedActions = orderSecondaryThenPrimary(actions).take(3)

        val collapsed = RemoteViews(pkg, R.layout.notif_reminder_collapsed).apply {
            setInt(R.id.notif_icon_wrap, "setBackgroundResource", theme.iconBgRes)
            setImageViewResource(R.id.notif_icon, iconRes)
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_subtitle, singleLineSub)
            bindBadge(this, badgeText, theme, scale)
        }

        val expanded = RemoteViews(pkg, R.layout.notif_reminder_expanded).apply {
            setInt(R.id.notif_icon_wrap, "setBackgroundResource", theme.iconBgRes)
            setImageViewResource(R.id.notif_icon, iconRes)

            setTextViewText(R.id.notif_title, title)
            setTextViewTextSize(R.id.notif_title, TypedValue.COMPLEX_UNIT_DIP, 19.5f * scale)
            bindBadge(this, badgeText, theme, scale)

            val displayBody = when {
                body.isNotBlank() -> body
                headerText.isNotBlank() -> headerText
                else -> ""
            }
            setTextViewText(R.id.notif_body, displayBody)
            setTextViewTextSize(R.id.notif_body, TypedValue.COMPLEX_UNIT_DIP, 13.5f * scale)
            setViewVisibility(R.id.notif_body, if (displayBody.isBlank()) View.GONE else View.VISIBLE)

            bindButtons(
                rv = this,
                buttonIds = intArrayOf(R.id.notif_btn_1, R.id.notif_btn_2, R.id.notif_btn_3),
                actions = orderedActions,
                scale = scale,
            )
        }

        return NotificationCardViews(collapsed = collapsed, expanded = expanded)
    }

    fun buildDigestCard(
        context: Context,
        theme: NotifCardTheme,
        @DrawableRes iconRes: Int,
        headerText: String,
        badgeText: String?,
        title: String,
        compactSummary: String,
        lines: List<String>,
        moreText: String?,
        actions: List<NotifCardAction>,
    ): NotificationCardViews {
        val pkg = context.packageName
        val scale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
        val orderedActions = orderSecondaryThenPrimary(actions).take(2)

        val collapsed = RemoteViews(pkg, R.layout.notif_digest_collapsed).apply {
            setInt(R.id.notif_icon_wrap, "setBackgroundResource", theme.iconBgRes)
            setImageViewResource(R.id.notif_icon, iconRes)
            setTextViewText(R.id.notif_title, title)
            setTextViewText(R.id.notif_subtitle, compactSummary)
            bindBadge(this, badgeText, theme, scale)
        }

        val lineIds = intArrayOf(R.id.notif_line_1, R.id.notif_line_2, R.id.notif_line_3, R.id.notif_line_4)
        val expanded = RemoteViews(pkg, R.layout.notif_digest_expanded).apply {
            setInt(R.id.notif_icon_wrap, "setBackgroundResource", theme.iconBgRes)
            setImageViewResource(R.id.notif_icon, iconRes)

            setTextViewText(R.id.notif_title, title)
            setTextViewTextSize(R.id.notif_title, TypedValue.COMPLEX_UNIT_DIP, 19.5f * scale)
            bindBadge(this, badgeText, theme, scale)

            lineIds.forEachIndexed { idx, viewId ->
                val text = lines.getOrNull(idx)
                if (text.isNullOrBlank()) {
                    setViewVisibility(viewId, View.GONE)
                } else {
                    setViewVisibility(viewId, View.VISIBLE)
                    setTextViewText(viewId, text)
                    setTextViewTextSize(viewId, TypedValue.COMPLEX_UNIT_DIP, 13.5f * scale)
                }
            }
            if (moreText.isNullOrBlank()) {
                setViewVisibility(R.id.notif_line_more, View.GONE)
            } else {
                setViewVisibility(R.id.notif_line_more, View.VISIBLE)
                setTextViewText(R.id.notif_line_more, moreText)
                setTextViewTextSize(R.id.notif_line_more, TypedValue.COMPLEX_UNIT_DIP, 12.5f * scale)
            }

            bindButtons(
                rv = this,
                buttonIds = intArrayOf(R.id.notif_btn_1, R.id.notif_btn_2),
                actions = orderedActions,
                scale = scale,
            )
        }

        return NotificationCardViews(collapsed = collapsed, expanded = expanded)
    }

    private fun bindBadge(
        rv: RemoteViews,
        badgeText: String?,
        theme: NotifCardTheme,
        scale: Float,
    ) {
        if (badgeText.isNullOrBlank()) {
            rv.setViewVisibility(R.id.notif_badge, View.GONE)
            return
        }
        rv.setViewVisibility(R.id.notif_badge, View.VISIBLE)
        rv.setTextViewText(R.id.notif_badge, badgeText)
        rv.setTextViewTextSize(R.id.notif_badge, TypedValue.COMPLEX_UNIT_DIP, 12f * scale)
        rv.setInt(R.id.notif_badge, "setBackgroundResource", theme.tagBgRes)
        rv.setColor(R.id.notif_badge, "setTextColor", theme.tagTextColorRes)
    }

    private fun bindButtons(
        rv: RemoteViews,
        buttonIds: IntArray,
        actions: List<NotifCardAction>,
        scale: Float,
    ) {
        if (actions.isEmpty()) {
            rv.setViewVisibility(R.id.notif_actions_row, View.GONE)
            return
        }
        rv.setViewVisibility(R.id.notif_actions_row, View.VISIBLE)
        val total = actions.size
        val btnTextDp = if (total >= 3) 14.5f else 16f
        buttonIds.forEachIndexed { idx, btnId ->
            val act = actions.getOrNull(idx)
            if (act == null) {
                rv.setViewVisibility(btnId, View.GONE)
            } else {
                rv.setViewVisibility(btnId, View.VISIBLE)
                rv.setTextViewText(btnId, formatActionLabel(act.label, total))
                rv.setTextViewTextSize(btnId, TypedValue.COMPLEX_UNIT_DIP, btnTextDp * scale)
                rv.setInt(btnId, "setBackgroundResource", act.style.bgRes)
                rv.setColor(btnId, "setTextColor", act.style.textColorRes)
                rv.setOnClickPendingIntent(btnId, act.pendingIntent)
            }
        }
    }
}
