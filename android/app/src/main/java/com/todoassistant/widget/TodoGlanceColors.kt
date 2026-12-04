package com.todoassistant.widget

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.glance.color.ColorProvider
import androidx.glance.material3.ColorProviders
import androidx.glance.unit.ColorProvider as GlanceColorProvider
import com.todoassistant.data.preferences.DevicePreferencesRepository

/**
 * W2-17: Theme-aware widget palette that respects the user's in-app themeMode (`light` / `dark` / `system`).
 */
data class WidgetPalette(
    val surface: GlanceColorProvider,
    val surfaceMuted: GlanceColorProvider,
    val surfaceElevated: GlanceColorProvider,
    val textPrimary: GlanceColorProvider,
    val textSecondary: GlanceColorProvider,
    val textTertiary: GlanceColorProvider,
    val hairline: GlanceColorProvider,
    val accent: GlanceColorProvider,
    val accentContainer: GlanceColorProvider,
    val onAccent: GlanceColorProvider,
    val danger: GlanceColorProvider,
    val dangerContainer: GlanceColorProvider,
    val warning: GlanceColorProvider,
    val warningContainer: GlanceColorProvider,
    val success: GlanceColorProvider,
    val successContainer: GlanceColorProvider,
)

/**
 * D7 / W2-17 / `01-系统集成界面设计.md` §8.2:
 * Custom iOS semantic light/dark color tokens for Glance widgets so home screen surfaces match
 * the app's blue/neutral aesthetic AND follow the user's explicit in-app Light/Dark preference.
 */
object TodoGlanceColors {
    private fun pair(day: Color, night: Color, themeMode: String): GlanceColorProvider = when (themeMode) {
        DevicePreferencesRepository.THEME_MODE_LIGHT -> ColorProvider(day = day, night = day)
        DevicePreferencesRepository.THEME_MODE_DARK -> ColorProvider(day = night, night = night)
        else -> ColorProvider(day = day, night = night)
    }

    fun paletteFor(themeMode: String): WidgetPalette = WidgetPalette(
        surface = pair(Color(0xF5FFFFFF), Color(0xF51C1C1E), themeMode),
        surfaceMuted = pair(Color(0xFFEFEFF4), Color(0xFF2C2C2E), themeMode),
        surfaceElevated = pair(Color(0xFFFFFFFF), Color(0xFF252528), themeMode),
        textPrimary = pair(Color(0xFF000000), Color(0xFFFFFFFF), themeMode),
        textSecondary = pair(Color(0xFF6C6C70), Color(0xFFAEAEB2), themeMode),
        textTertiary = pair(Color(0xFF8E8E93), Color(0xFF636366), themeMode),
        hairline = pair(Color(0xFFC6C6C8), Color(0xFF38383A), themeMode),
        accent = pair(Color(0xFF007AFF), Color(0xFF0A84FF), themeMode),
        accentContainer = pair(Color(0xFFE5F1FF), Color(0xFF0A2E5C), themeMode),
        onAccent = pair(Color(0xFFFFFFFF), Color(0xFFFFFFFF), themeMode),
        danger = pair(Color(0xFFFF3B30), Color(0xFFFF453A), themeMode),
        dangerContainer = pair(Color(0xFFFFECEA), Color(0xFF471614), themeMode),
        warning = pair(Color(0xFFFF9500), Color(0xFFFF9F0A), themeMode),
        warningContainer = pair(Color(0xFFFFF4E5), Color(0xFF472D05), themeMode),
        success = pair(Color(0xFF34C759), Color(0xFF30D158), themeMode),
        successContainer = pair(Color(0xFFEAF9EE), Color(0xFF0E3E1C), themeMode),
    )

    val surface: GlanceColorProvider = ColorProvider(
        day = Color(0xF5FFFFFF),
        night = Color(0xF51C1C1E),
    )
    val surfaceMuted: GlanceColorProvider = ColorProvider(
        day = Color(0xFFEFEFF4),
        night = Color(0xFF2C2C2E),
    )
    val surfaceElevated: GlanceColorProvider = ColorProvider(
        day = Color(0xFFFFFFFF),
        night = Color(0xFF252528),
    )
    val textPrimary: GlanceColorProvider = ColorProvider(
        day = Color(0xFF000000),
        night = Color(0xFFFFFFFF),
    )
    val textSecondary: GlanceColorProvider = ColorProvider(
        day = Color(0xFF6C6C70),
        night = Color(0xFFAEAEB2),
    )
    val textTertiary: GlanceColorProvider = ColorProvider(
        day = Color(0xFF8E8E93),
        night = Color(0xFF636366),
    )
    val hairline: GlanceColorProvider = ColorProvider(
        day = Color(0xFFC6C6C8),
        night = Color(0xFF38383A),
    )
    val accent: GlanceColorProvider = ColorProvider(
        day = Color(0xFF007AFF),
        night = Color(0xFF0A84FF),
    )
    val accentContainer: GlanceColorProvider = ColorProvider(
        day = Color(0xFFE5F1FF),
        night = Color(0xFF0A2E5C),
    )
    val onAccent: GlanceColorProvider = ColorProvider(
        day = Color(0xFFFFFFFF),
        night = Color(0xFFFFFFFF),
    )
    val danger: GlanceColorProvider = ColorProvider(
        day = Color(0xFFFF3B30),
        night = Color(0xFFFF453A),
    )
    val dangerContainer: GlanceColorProvider = ColorProvider(
        day = Color(0xFFFFECEA),
        night = Color(0xFF471614),
    )
    val warning: GlanceColorProvider = ColorProvider(
        day = Color(0xFFFF9500),
        night = Color(0xFFFF9F0A),
    )
    val warningContainer: GlanceColorProvider = ColorProvider(
        day = Color(0xFFFFF4E5),
        night = Color(0xFF472D05),
    )
    val success: GlanceColorProvider = ColorProvider(
        day = Color(0xFF34C759),
        night = Color(0xFF30D158),
    )
    val successContainer: GlanceColorProvider = ColorProvider(
        day = Color(0xFFEAF9EE),
        night = Color(0xFF0E3E1C),
    )

    val glanceThemeColors = ColorProviders(
        light = lightColorScheme(
            primary = Color(0xFF007AFF),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFE5F1FF),
            onPrimaryContainer = Color(0xFF0051A8),
            secondary = Color(0xFFFF9500),
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFFFF4E5),
            onSecondaryContainer = Color(0xFF995700),
            tertiary = Color(0xFF34C759),
            onTertiary = Color.White,
            error = Color(0xFFFF3B30),
            onError = Color.White,
            errorContainer = Color(0xFFFFECEA),
            onErrorContainer = Color(0xFFB71C1C),
            background = Color(0xFFF2F2F7),
            onBackground = Color(0xFF000000),
            surface = Color(0xF5FFFFFF),
            onSurface = Color(0xFF000000),
            surfaceVariant = Color(0xFFEFEFF4),
            onSurfaceVariant = Color(0xFF6C6C70),
            outline = Color(0xFFC6C6C8),
        ),
        dark = darkColorScheme(
            primary = Color(0xFF0A84FF),
            onPrimary = Color.White,
            primaryContainer = Color(0xFF0A2E5C),
            onPrimaryContainer = Color(0xFF82C4FF),
            secondary = Color(0xFFFF9F0A),
            onSecondary = Color.Black,
            secondaryContainer = Color(0xFF472D05),
            onSecondaryContainer = Color(0xFFFFCA7A),
            tertiary = Color(0xFF30D158),
            onTertiary = Color.Black,
            error = Color(0xFFFF453A),
            onError = Color.White,
            errorContainer = Color(0xFF471614),
            onErrorContainer = Color(0xFFFF9B94),
            background = Color(0xFF000000),
            onBackground = Color(0xFFFFFFFF),
            surface = Color(0xF51C1C1E),
            onSurface = Color(0xFFFFFFFF),
            surfaceVariant = Color(0xFF2C2C2E),
            onSurfaceVariant = Color(0xFFAEAEB2),
            outline = Color(0xFF38383A),
        ),
    )
}
