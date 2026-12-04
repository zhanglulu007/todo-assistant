package com.todoassistant.widget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.UserManager
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Box
import androidx.glance.layout.fillMaxSize
import com.todoassistant.MainActivity
import com.todoassistant.R
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.ui.quickadd.QuickAddActivity
import dagger.hilt.android.EntryPointAccessors

/**
 * Glance Quick Add Widget backed by native XML RemoteViews for crisp typography & balanced proportions:
 * - 1×1: centered 40dp circular blue `+` button -> QuickAddActivity.
 * - 2×1+: full-height rounded input bar ("记一笔…") + matching circular mic button -> voice assistant.
 */
class QuickAddWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val userUnlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
        if (!userUnlocked) {
            provideContent {
                GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                    QuickAddWidgetContent(themeMode = DevicePreferencesRepository.THEME_MODE_SYSTEM)
                }
            }
            return
        }
        val prefsRepo = EntryPointAccessors.fromApplication(
            context.applicationContext,
            WidgetEntryPoint::class.java,
        ).preferencesRepository()
        val initialTheme = prefsRepo.cachedThemeMode

        provideContent {
            val themeMode by remember { prefsRepo.themeModeFlow }.collectAsState(initial = initialTheme)
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                QuickAddWidgetContent(themeMode = themeMode)
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                QuickAddWidgetContent(forceBar = true, themeMode = DevicePreferencesRepository.THEME_MODE_SYSTEM)
            }
        }
    }
}

@Composable
private fun QuickAddWidgetContent(
    forceBar: Boolean = false,
    themeMode: String = DevicePreferencesRepository.THEME_MODE_SYSTEM,
) {
    val size = LocalSize.current
    val context = LocalContext.current
    val theme = WidgetThemeSpec.resolve(context, themeMode)
    val scale = WidgetThemeSpec.effectiveTextScale(context.resources.configuration.fontScale)
    val isBar = forceBar || size.width >= 105.dp
    val isNarrowBar = !forceBar && size.width < 190.dp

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

    val rv = if (!isBar) {
        RemoteViews(context.packageName, R.layout.widget_quickadd_square).apply {
            setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
            setOnClickPendingIntent(R.id.widget_root, quickAddPi)
            setOnClickPendingIntent(R.id.qa_plus_btn, quickAddPi)
        }
    } else {
        val layoutRes = if (isNarrowBar) R.layout.widget_quickadd_bar_compact else R.layout.widget_quickadd_bar
        val textSizeDp = (if (isNarrowBar) 12.2f else 13.5f) * scale
        RemoteViews(context.packageName, layoutRes).apply {
            setInt(R.id.widget_root, "setBackgroundColor", theme.surfaceColor)
            setInt(R.id.qa_input_pill, "setBackgroundResource", theme.inputPillBg)
            setInt(R.id.qa_mic_btn, "setBackgroundResource", theme.circleAccentSoftBg)
            setTextColor(R.id.qa_placeholder, theme.textSecondary)
            setTextViewTextSize(R.id.qa_placeholder, TypedValue.COMPLEX_UNIT_DIP, textSizeDp)
            setOnClickPendingIntent(R.id.qa_input_pill, quickAddPi)
            setOnClickPendingIntent(R.id.qa_mic_btn, voicePi)
        }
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
