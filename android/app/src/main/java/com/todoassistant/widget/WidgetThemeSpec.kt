package com.todoassistant.widget

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import com.todoassistant.R
import com.todoassistant.data.preferences.DevicePreferencesRepository

/**
 * Resolved light/dark colors and drawable resources for native XML RemoteViews home screen widgets,
 * honoring the user's explicit in-app themeMode (`light` / `dark` / `system`).
 */
internal data class WidgetThemeSpec(
    val isDark: Boolean,
    @ColorInt val surfaceColor: Int,
    @ColorInt val dangerCardColor: Int,
    @ColorInt val textPrimary: Int,
    @ColorInt val textSecondary: Int,
    @ColorInt val textTertiary: Int,
    @ColorInt val accent: Int,
    @ColorInt val onAccent: Int,
    @ColorInt val warning: Int,
    @ColorInt val warningText: Int,
    @ColorInt val danger: Int,
    @ColorInt val success: Int,
    @ColorInt val divider: Int,
    @ColorInt val onContrast: Int,
    @DrawableRes val pillMutedBg: Int,
    @DrawableRes val pillElevatedBg: Int,
    @DrawableRes val pillAccentSoftBg: Int,
    @DrawableRes val pillDangerSoftBg: Int,
    @DrawableRes val pillWarningSoftBg: Int,
    @DrawableRes val pillSuccessSoftBg: Int,
    @DrawableRes val circleMutedBg: Int,
    @DrawableRes val circleAccentSoftBg: Int,
    @DrawableRes val circleWarningSoftBg: Int,
    @DrawableRes val capsuleWarningSoftBg: Int,
    @DrawableRes val capsuleMutedBg: Int,
    @DrawableRes val capsuleContrastBg: Int,
    @DrawableRes val plusNeutralIconRes: Int,
    @DrawableRes val inputPillBg: Int,
) {
    companion object {
        fun resolve(context: Context, themeMode: String): WidgetThemeSpec {
            val isDark = when (themeMode) {
                DevicePreferencesRepository.THEME_MODE_LIGHT -> false
                DevicePreferencesRepository.THEME_MODE_DARK -> true
                else -> {
                    val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    nightMask == Configuration.UI_MODE_NIGHT_YES
                }
            }
            return if (isDark) {
                WidgetThemeSpec(
                    isDark = true,
                    surfaceColor = 0xFA1C1C1E.toInt(),
                    dangerCardColor = 0xFF331413.toInt(),
                    textPrimary = 0xFFF5F5F7.toInt(),
                    textSecondary = 0xFFAEAEB2.toInt(),
                    textTertiary = 0xFF8E8E93.toInt(),
                    accent = 0xFF0A84FF.toInt(),
                    onAccent = 0xFFFFFFFF.toInt(),
                    warning = 0xFFFF9F0A.toInt(),
                    warningText = 0xFFFFB340.toInt(),
                    danger = 0xFFFF453A.toInt(),
                    success = 0xFF30D158.toInt(),
                    divider = 0xFF2C2C2E.toInt(),
                    onContrast = 0xFF1C1C1E.toInt(),
                    pillMutedBg = R.drawable.widget_pill_muted_dark,
                    pillElevatedBg = R.drawable.widget_pill_elevated_dark,
                    pillAccentSoftBg = R.drawable.widget_pill_accent_soft_dark,
                    pillDangerSoftBg = R.drawable.widget_pill_danger_soft_dark,
                    pillWarningSoftBg = R.drawable.widget_pill_warning_soft_dark,
                    pillSuccessSoftBg = R.drawable.widget_pill_success_soft_dark,
                    circleMutedBg = R.drawable.widget_circle_muted_dark,
                    circleAccentSoftBg = R.drawable.widget_circle_accent_soft_dark,
                    circleWarningSoftBg = R.drawable.widget_circle_warning_soft_dark,
                    capsuleWarningSoftBg = R.drawable.widget_capsule_warning_soft_dark,
                    capsuleMutedBg = R.drawable.widget_capsule_muted_dark,
                    capsuleContrastBg = R.drawable.widget_capsule_dark_dark,
                    plusNeutralIconRes = R.drawable.ic_widget_plus_white,
                    inputPillBg = R.drawable.widget_input_pill_dark,
                )
            } else {
                WidgetThemeSpec(
                    isDark = false,
                    surfaceColor = 0xFAFFFFFF.toInt(),
                    dangerCardColor = 0xFFFFF3F2.toInt(),
                    textPrimary = 0xFF1C1C1E.toInt(),
                    textSecondary = 0xFF6C6C70.toInt(),
                    textTertiary = 0xFF8E8E93.toInt(),
                    accent = 0xFF007AFF.toInt(),
                    onAccent = 0xFFFFFFFF.toInt(),
                    warning = 0xFFFF9500.toInt(),
                    warningText = 0xFFC46200.toInt(),
                    danger = 0xFFFF3B30.toInt(),
                    success = 0xFF28A745.toInt(),
                    divider = 0xFFEFEFF4.toInt(),
                    onContrast = 0xFFFFFFFF.toInt(),
                    pillMutedBg = R.drawable.widget_pill_muted_light,
                    pillElevatedBg = R.drawable.widget_pill_elevated_light,
                    pillAccentSoftBg = R.drawable.widget_pill_accent_soft_light,
                    pillDangerSoftBg = R.drawable.widget_pill_danger_soft_light,
                    pillWarningSoftBg = R.drawable.widget_pill_warning_soft_light,
                    pillSuccessSoftBg = R.drawable.widget_pill_success_soft_light,
                    circleMutedBg = R.drawable.widget_circle_muted_light,
                    circleAccentSoftBg = R.drawable.widget_circle_accent_soft_light,
                    circleWarningSoftBg = R.drawable.widget_circle_warning_soft_light,
                    capsuleWarningSoftBg = R.drawable.widget_capsule_warning_soft_light,
                    capsuleMutedBg = R.drawable.widget_capsule_muted_light,
                    capsuleContrastBg = R.drawable.widget_capsule_dark_light,
                    plusNeutralIconRes = R.drawable.ic_widget_plus_dark,
                    inputPillBg = R.drawable.widget_input_pill_light,
                )
            }
        }

        /**
         * Softly bounds font scaling in compact desktop widgets so MiSans @ 1.1x / 1.3x
         * remains crisp and harmonious without breaking card proportions.
         */
        fun effectiveTextScale(rawFontScale: Float): Float = when {
            rawFontScale <= 1.0f -> rawFontScale.coerceAtLeast(0.90f)
            else -> 1.0f + ((rawFontScale - 1.0f) * 0.45f).coerceAtMost(0.16f)
        }
    }
}
