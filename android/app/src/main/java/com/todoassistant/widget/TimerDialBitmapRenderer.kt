package com.todoassistant.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.LruCache
import kotlin.math.roundToInt

/**
 * Renders ultra-crisp anti-aliased circular dial / progress ring bitmaps for Scheme A
 * TimerWidget (`RemoteViews.setImageViewBitmap`), keeping IPC payload compact (~230–300 KB).
 *
 * Uses a bounded 4 MB in-memory [LruCache] keyed by quantized 1% progress buckets so idle dials
 * and repeated widget refreshes never reallocate/re-rasterize identical rings.
 */
internal object TimerDialBitmapRenderer {

    private data class DialCacheKey(
        val sizePx: Int,
        val quantizedPct: Int,
        val isOvertime: Boolean,
        val isDark: Boolean,
        val isIdle: Boolean,
    )

    private const val MAX_CACHE_BYTES = 4 * 1024 * 1024

    private val ringCache = object : LruCache<DialCacheKey, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: DialCacheKey, value: Bitmap): Int =
            value.allocationByteCount.coerceAtLeast(1)
    }

    internal fun quantizeProgressPct(progressFraction: Float): Int =
        (progressFraction.coerceIn(0.05f, 1.0f) * 100f).roundToInt().coerceIn(5, 100)

    /**
     * Draws (or returns cached) smooth circular ring dial with rounded stroke caps.
     *
     * @param sizePx bitmap width & height in pixels (e.g. 260px for ~96dp crisp Retina look).
     * @param progressFraction 0f..1f arc sweep fraction (e.g. 0.75f decorative idle arc, or live progress).
     * @param isOvertime true uses vibrant red danger ring; false uses warm orange gradient ring.
     * @param isDark true adapts background track opacity/color for dark surfaces.
     * @param isIdle true uses clean neutral track (`#EFEFF4`); false uses warm tinted track (`#FFF0DD`).
     */
    fun renderRing(
        sizePx: Int = 260,
        progressFraction: Float,
        isOvertime: Boolean,
        isDark: Boolean,
        isIdle: Boolean,
    ): Bitmap {
        val safeSize = sizePx.coerceIn(96, 320)
        val quantizedPct = quantizeProgressPct(progressFraction)
        val key = DialCacheKey(
            sizePx = safeSize,
            quantizedPct = quantizedPct,
            isOvertime = isOvertime,
            isDark = isDark,
            isIdle = isIdle,
        )
        ringCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        val bitmap = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val strokeWidth = safeSize * (if (isIdle) 0.068f else 0.074f)
        val inset = strokeWidth * 0.65f
        val oval = RectF(inset, inset, safeSize - inset, safeSize - inset)

        val trackColor = when {
            isOvertime && isDark -> 0x45FF453A
            isOvertime -> 0x29FF3B30
            isIdle && isDark -> 0xFF2C2C2E.toInt()
            isIdle -> 0xFFEFEFF4.toInt()
            isDark -> 0x3DFF9F0A
            else -> 0xFFFFF0DD.toInt()
        }

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            color = trackColor
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawOval(oval, trackPaint)

        val clamped = quantizedPct / 100f
        val sweepDegrees = clamped * 360f
        val cx = safeSize / 2f
        val cy = safeSize / 2f

        val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            if (isOvertime) {
                color = if (isDark) 0xFFFF453A.toInt() else 0xFFFF3B30.toInt()
            } else {
                val startColor = if (isDark) 0xFFFFB833.toInt() else 0xFFFFB02E.toInt()
                val endColor = if (isDark) 0xFFFF7A00.toInt() else 0xFFFF7800.toInt()
                shader = SweepGradient(cx, cy, intArrayOf(startColor, endColor, startColor), floatArrayOf(0f, 0.72f, 1f))
            }
        }

        canvas.save()
        canvas.rotate(-90f, cx, cy)
        if (clamped >= 0.999f) {
            canvas.drawOval(oval, arcPaint)
        } else {
            canvas.drawArc(oval, 0f, sweepDegrees, false, arcPaint)
        }
        canvas.restore()

        ringCache.put(key, bitmap)
        return bitmap
    }

    fun clearCache() {
        ringCache.evictAll()
    }
}
