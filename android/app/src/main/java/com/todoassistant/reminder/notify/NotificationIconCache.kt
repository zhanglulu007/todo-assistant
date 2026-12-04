package com.todoassistant.reminder.notify

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Icon
import androidx.core.content.ContextCompat
import com.todoassistant.R
import java.util.concurrent.ConcurrentHashMap

/**
 * Renders and caches semantic circular notification icons and the hollow glass-ring tracker
 * cursor for Android 16/17 Live Update & HyperOS Super Island cards.
 */
object NotificationIconCache {
    private const val ICON_SIZE_DP = 72
    private const val TRACKER_SIZE_DP = 22
    private val cache = ConcurrentHashMap<String, Bitmap>()

    fun redAlarmCircleBitmap(context: Context): Bitmap =
        getOrCreateMinimalCircle(
            context = context,
            key = "red_alarm_minimal",
            topColor = 0xFFFF453A.toInt(),
            bottomColor = 0xFFD92D20.toInt(),
            drawableRes = R.drawable.ic_stat_alarm,
        )

    fun orangeTimerCircleBitmap(context: Context): Bitmap =
        getOrCreateMinimalCircle(
            context = context,
            key = "blue_timer_minimal",
            topColor = 0xFF1A8CFF.toInt(),
            bottomColor = 0xFF0066E6.toInt(),
            drawableRes = R.drawable.ic_stat_timer,
        )

    fun redAlarmCircleIcon(context: Context): Icon =
        Icon.createWithBitmap(redAlarmCircleBitmap(context))

    fun orangeTimerCircleIcon(context: Context): Icon =
        Icon.createWithBitmap(orangeTimerCircleBitmap(context))

    /**
     * Minimalist hollow glass ring cursor for Android 16/17
     * `Notification.ProgressStyle.setProgressTrackerIcon`.
     */
    fun progressTrackerGlassRingIcon(
        context: Context,
        isOvertime: Boolean,
    ): Icon {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val isDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val sizePx = (TRACKER_SIZE_DP * density).toInt().coerceIn(44, 88)
        val key = "minimal_hollow_ring_${if (isOvertime) "ot" else "run"}_${if (isDark) "d" else "l"}_$sizePx"
        val bmp = cache.getOrPut(key) {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val r = sizePx / 2f

            // 1. Crisp separation outer halo
            val haloColor = if (isDark) 0xFF1C1C1E.toInt() else 0xFFFFFFFF.toInt()
            canvas.drawCircle(
                r,
                r,
                r * 0.90f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = haloColor
                },
            )

            // 2. Vivid sapphire-blue (or crimson overtime) ring body
            val ringColor = when {
                isOvertime && isDark -> 0xFFFF453A.toInt()
                isOvertime -> 0xFFE5383B.toInt()
                isDark -> 0xFF38BDF8.toInt()
                else -> 0xFF2563EB.toInt()
            }
            canvas.drawCircle(
                r,
                r,
                r * 0.68f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = ringColor
                },
            )

            // 3. Clean hollow center hole
            canvas.drawCircle(
                r,
                r,
                r * 0.30f,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = haloColor
                },
            )
            bitmap
        }
        return Icon.createWithBitmap(bmp)
    }

    private fun getOrCreateMinimalCircle(
        context: Context,
        key: String,
        topColor: Int,
        bottomColor: Int,
        drawableRes: Int,
    ): Bitmap {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val cacheKey = "${key}_${(ICON_SIZE_DP * density).toInt()}"
        return cache.getOrPut(cacheKey) {
            val sizePx = (ICON_SIZE_DP * density).toInt().coerceAtLeast(96)
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val radius = sizePx / 2f

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f,
                    0f,
                    0f,
                    sizePx.toFloat(),
                    topColor,
                    bottomColor,
                    Shader.TileMode.CLAMP,
                )
            }
            canvas.drawCircle(radius, radius, radius, bgPaint)

            val drawable = ContextCompat.getDrawable(context, drawableRes)?.mutate()
            if (drawable != null) {
                drawable.setTint(0xFFFFFFFF.toInt())
                val inset = (sizePx * 0.25f).toInt()
                drawable.setBounds(inset, inset, sizePx - inset, sizePx - inset)
                drawable.draw(canvas)
            }
            bitmap
        }
    }
}
