package com.todoassistant.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.TypedValue
import android.widget.RemoteViews
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.ui.quickadd.QuickAddActivity

/**
 * Pure native XML RemoteViews builder for Quick Add widgets:
 * - 1×1: centered 40dp circular blue `+` button -> QuickAddActivity.
 * - 2×1+: full-height rounded input bar ("记一笔…") + matching circular mic button -> voice assistant.
 */
object QuickAddWidget {

    internal fun buildForWidget(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        themeMode: String,
    ): RemoteViews {
        val theme = WidgetThemeSpec.resolve(context, themeMode)
        val scale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
        val (quickAddPi, voicePi) = buildPendingIntents(context)

        return WidgetThemeSpec.buildResponsiveRemoteViews(
            manager = manager,
            appWidgetId = appWidgetId,
            defaultWidthDp = 64f,
            defaultHeightDp = 64f,
        ) { widthDp, _, _ ->
            buildForWidth(
                context = context,
                widthDp = widthDp,
                forceBar = false,
                theme = theme,
                scale = scale,
                quickAddPi = quickAddPi,
                voicePi = voicePi,
            )
        }
    }

    internal fun buildPreviewRemoteViews(
        context: Context,
        themeMode: String = DevicePreferencesRepository.THEME_MODE_SYSTEM,
    ): RemoteViews {
        val theme = WidgetThemeSpec.resolve(context, themeMode)
        val scale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
        val (quickAddPi, voicePi) = buildPendingIntents(context)
        return buildForWidth(
            context = context,
            widthDp = 240f,
            forceBar = true,
            theme = theme,
            scale = scale,
            quickAddPi = quickAddPi,
            voicePi = voicePi,
        )
    }

    private fun buildPendingIntents(context: Context): Pair<PendingIntent, PendingIntent> {
        val quickAddIntent = Intent(context, QuickAddActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val quickAddPi = PendingIntent.getActivity(
            context,
            6_100_001,
            quickAddIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val voiceAssistantIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("todoassistant://assistant?voice=1"),
            context,
            MainActivity::class.java,
        ).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val voicePi = PendingIntent.getActivity(
            context,
            6_100_002,
            voiceAssistantIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return quickAddPi to voicePi
    }

    private fun buildForWidth(
        context: Context,
        widthDp: Float,
        forceBar: Boolean,
        theme: WidgetThemeSpec,
        scale: Float,
        quickAddPi: PendingIntent,
        voicePi: PendingIntent,
    ): RemoteViews {
        val isBar = forceBar || widthDp >= 105f
        val isNarrowBar = !forceBar && widthDp < 190f
        return if (!isBar) {
            RemoteViews(context.packageName, R.layout.widget_quickadd_square).apply {
                setInt(R.id.widget_root, "setBackgroundResource", theme.surfaceBg)
                setOnClickPendingIntent(R.id.widget_root, quickAddPi)
                setOnClickPendingIntent(R.id.qa_plus_btn, quickAddPi)
            }
        } else {
            val layoutRes = if (isNarrowBar) R.layout.widget_quickadd_bar_compact else R.layout.widget_quickadd_bar
            val textSizeDp = (if (isNarrowBar) 12.2f else 13.5f) * scale
            RemoteViews(context.packageName, layoutRes).apply {
                setInt(R.id.widget_root, "setBackgroundResource", theme.surfaceBg)
                setInt(R.id.qa_input_pill, "setBackgroundResource", theme.inputPillBg)
                setInt(R.id.qa_mic_btn, "setBackgroundResource", theme.circleAccentSoftBg)
                setTextColor(R.id.qa_placeholder, theme.textSecondary)
                setTextViewTextSize(R.id.qa_placeholder, TypedValue.COMPLEX_UNIT_DIP, textSizeDp)
                setOnClickPendingIntent(R.id.qa_input_pill, quickAddPi)
                setOnClickPendingIntent(R.id.qa_mic_btn, voicePi)
            }
        }
    }
}
