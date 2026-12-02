package com.todoassistant.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.appWidgetBackground
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.todoassistant.MainActivity
import com.todoassistant.ui.quickadd.QuickAddActivity

/**
 * v1.1 Glance 1.2 Quick Add Widget (`01-系统集成界面设计.md` §8.1 / §8.3).
 * - 1×1: centered rounded `+` button -> `QuickAddActivity`.
 * - 2×1+: `"记一笔…"` input bar -> `QuickAddActivity` + mic button -> `todoassistant://assistant?voice=1`.
 */
class QuickAddWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(
        setOf(SIZE_1X1, SIZE_2X1, SIZE_4X1),
    )

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                QuickAddWidgetContent()
            }
        }
    }

    override suspend fun providePreview(context: Context, widgetCategory: Int) {
        provideContent {
            GlanceTheme(colors = TodoGlanceColors.glanceThemeColors) {
                QuickAddWidgetContent(forceBar = true)
            }
        }
    }

    companion object {
        val SIZE_1X1 = DpSize(48.dp, 48.dp)
        val SIZE_2X1 = DpSize(110.dp, 48.dp)
        val SIZE_4X1 = DpSize(240.dp, 48.dp)
    }
}

@Composable
private fun QuickAddWidgetContent(forceBar: Boolean = false) {
    val size = LocalSize.current
    val context = LocalContext.current
    val isBar = forceBar || size.width >= 100.dp

    val quickAddIntent = Intent(context, QuickAddActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }
    val voiceAssistantIntent = Intent(
        Intent.ACTION_VIEW,
        Uri.parse("todoassistant://assistant?voice=1"),
        context,
        MainActivity::class.java,
    ).apply {
        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
    }

    if (!isBar) {
        Box(
            modifier = GlanceModifier
                .fillMaxSize()
                .appWidgetBackground()
                .background(TodoGlanceColors.surface)
                .cornerRadius(android.R.dimen.system_app_widget_background_radius)
                .clickable(actionStartActivity(quickAddIntent)),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = GlanceModifier
                    .size(38.dp)
                    .background(TodoGlanceColors.accent)
                    .cornerRadius(19.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+",
                    style = TextStyle(
                        color = TodoGlanceColors.onAccent,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
        return
    }

    Row(
        modifier = GlanceModifier
            .fillMaxSize()
            .appWidgetBackground()
            .background(TodoGlanceColors.surface)
            .cornerRadius(android.R.dimen.system_app_widget_background_radius)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = GlanceModifier
                .defaultWeight()
                .background(TodoGlanceColors.surfaceMuted)
                .cornerRadius(14.dp)
                .clickable(actionStartActivity(quickAddIntent))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "+",
                style = TextStyle(
                    color = TodoGlanceColors.accent,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Spacer(modifier = GlanceModifier.width(6.dp))
            Text(
                text = "记一笔…",
                style = TextStyle(
                    color = TodoGlanceColors.textSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
        }

        Spacer(modifier = GlanceModifier.width(8.dp))

        Box(
            modifier = GlanceModifier
                .size(34.dp)
                .background(TodoGlanceColors.accentContainer)
                .cornerRadius(17.dp)
                .clickable(actionStartActivity(voiceAssistantIntent)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "🎙",
                style = TextStyle(
                    color = TodoGlanceColors.accent,
                    fontSize = 15.sp,
                ),
            )
        }
    }
}
