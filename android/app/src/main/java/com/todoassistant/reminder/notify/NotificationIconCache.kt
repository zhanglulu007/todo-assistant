package com.todoassistant.reminder.notify

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Icon
import androidx.core.content.ContextCompat
import com.todoassistant.R
import java.util.concurrent.ConcurrentHashMap

/**
 * T-B1 / T-B5 (N2-04): Renders and caches 72dp circular semantic `largeIcon` bitmaps
 * for HyperOS Focus / Live Update notification cards (red alarm circle `#FF3B30`, orange timer `#FF9500`).
 */
object NotificationIconCache {
    private const val ICON_SIZE_DP = 72
    private val cache = ConcurrentHashMap<String, Bitmap>()

    fun redAlarmCircleBitmap(context: Context): Bitmap =
        getOrCreate(context, key = "red_alarm", bgColor = 0xFFFF3B30.toInt(), drawableRes = R.drawable.ic_stat_alarm)

    fun orangeTimerCircleBitmap(context: Context): Bitmap =
        getOrCreate(context, key = "orange_timer", bgColor = 0xFFFF9500.toInt(), drawableRes = R.drawable.ic_stat_timer)

    fun redAlarmCircleIcon(context: Context): Icon =
        Icon.createWithBitmap(redAlarmCircleBitmap(context))

    fun orangeTimerCircleIcon(context: Context): Icon =
        Icon.createWithBitmap(orangeTimerCircleBitmap(context))

    private fun getOrCreate(
        context: Context,
        key: String,
        bgColor: Int,
        drawableRes: Int,
    ): Bitmap {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val cacheKey = "${key}_${(ICON_SIZE_DP * density).toInt()}"
        return cache.getOrPut(cacheKey) {
            val sizePx = (ICON_SIZE_DP * density).toInt().coerceAtLeast(72)
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = bgColor
                style = Paint.Style.FILL
            }
            val radius = sizePx / 2f
            canvas.drawCircle(radius, radius, radius, paint)

            val drawable = ContextCompat.getDrawable(context, drawableRes)?.mutate()
            if (drawable != null) {
                drawable.setTint(0xFFFFFFFF.toInt())
                val inset = (sizePx * 0.24f).toInt()
                drawable.setBounds(inset, inset, sizePx - inset, sizePx - inset)
                drawable.draw(canvas)
            }
            bitmap
        }
    }
}
