package com.todoassistant.widget

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.glance.color.ColorProvider
import androidx.glance.material3.ColorProviders
import androidx.glance.unit.ColorProvider as GlanceColorProvider

/**
 * D7 / `01-系统集成界面设计.md` §8.2:
 * Custom iOS semantic light/dark color tokens for Glance widgets so home screen surfaces match
 * the app's blue/neutral aesthetic instead of inheriting Material You dynamic purple.
 */
object TodoGlanceColors {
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
