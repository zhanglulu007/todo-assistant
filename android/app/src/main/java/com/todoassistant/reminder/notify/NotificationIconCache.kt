package com.todoassistant.reminder.notify

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Icon
import androidx.core.content.ContextCompat
import com.todoassistant.R
import java.util.concurrent.ConcurrentHashMap

/**
 * Renders and caches semantic circular notification icons, the unified '05 琉璃叠卡' squircle
 * badge for HyperOS 4 Super Island / Focus cards, and the hollow glass-ring tracker cursor.
 */
object NotificationIconCache {
    private const val ICON_SIZE_DP = 72
    private const val HERO_SQUIRCLE_SIZE_DP = 44
    private const val ISLAND_BADGE_SIZE_DP = 32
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
     * Unified '05 琉璃叠卡' rounded-square app icon bitmap (mirrors [IslandOverlayActivity] 1.42x
     * adaptive-safe zoom and 12dp/44dp corner ratio) for Focus Card hero & punch-hole island badges.
     */
    fun glassAppSquircleBitmap(context: Context, sizeDp: Int = HERO_SQUIRCLE_SIZE_DP): Bitmap {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val sizePx = (sizeDp * density).toInt().coerceIn(72, 220)
        val key = "glass_05_squircle_$sizePx"
        return cache.getOrPut(key) {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val corner = sizePx * (12f / 44f)
            val clipPath = Path().apply {
                addRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), corner, corner, Path.Direction.CW)
            }
            canvas.save()
            canvas.clipPath(clipPath)
            val scaled = (sizePx * 1.42f).toInt()
            val offset = (sizePx - scaled) / 2
            ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)?.mutate()?.let { bg ->
                bg.setBounds(offset, offset, offset + scaled, offset + scaled)
                bg.draw(canvas)
            }
            ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)?.mutate()?.let { fg ->
                fg.setBounds(offset, offset, offset + scaled, offset + scaled)
                fg.draw(canvas)
            }
            canvas.restore()
            bitmap
        }
    }

    fun glassIslandBadgeIcon(context: Context): Icon =
        Icon.createWithBitmap(glassAppSquircleBitmap(context, sizeDp = ISLAND_BADGE_SIZE_DP))

    /**
     * Crimson rounded-square alarm icon matching [IslandOverlayActivity]'s overtime/alarm hero tile.
     */
    fun redAlarmSquircleBitmap(context: Context, sizeDp: Int = HERO_SQUIRCLE_SIZE_DP): Bitmap =
        getOrCreateSquircleBadge(
            context = context,
            key = "red_alarm_squircle_$sizeDp",
            sizeDp = sizeDp,
            topColor = 0xFFFF453A.toInt(),
            bottomColor = 0xFFD92D20.toInt(),
            drawableRes = R.drawable.ic_stat_alarm,
        )

    fun redAlarmSquircleIcon(context: Context): Icon =
        Icon.createWithBitmap(redAlarmSquircleBitmap(context, sizeDp = ISLAND_BADGE_SIZE_DP))

    fun blueReminderSquircleBitmap(context: Context, sizeDp: Int = HERO_SQUIRCLE_SIZE_DP): Bitmap =
        getOrCreateSquircleBadge(
            context = context,
            key = "blue_reminder_squircle_$sizeDp",
            sizeDp = sizeDp,
            topColor = 0xFF1A8CFF.toInt(),
            bottomColor = 0xFF0066E6.toInt(),
            drawableRes = R.drawable.ic_stat_reminder,
        )

    fun blueReminderSquircleIcon(context: Context): Icon =
        Icon.createWithBitmap(blueReminderSquircleBitmap(context, sizeDp = ISLAND_BADGE_SIZE_DP))

    /**
     * Crisp circular action icon for HyperOS 4 Focus `actions` (`type=0` circular buttons):
     * secondary frosted pill with clock glyph, or primary solid blue/red circle with white check.
     */
    fun focusActionCircleIcon(
        context: Context,
        isPrimary: Boolean,
        isDanger: Boolean,
        isDark: Boolean,
    ): Icon {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val sizePx = (40 * density).toInt().coerceIn(72, 160)
        val key = "focus_act_${if (isPrimary) "p" else "s"}_${if (isDanger) "r" else "b"}_${if (isDark) "d" else "l"}_$sizePx"
        val bmp = cache.getOrPut(key) {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val r = sizePx / 2f
            val bgColor = when {
                isPrimary && isDanger && isDark -> 0xFFFF453A.toInt()
                isPrimary && isDanger -> 0xFFFF3B30.toInt()
                isPrimary && isDark -> 0xFF0A84FF.toInt()
                isPrimary -> 0xFF007AFF.toInt()
                isDark -> 0xFF2C2C2E.toInt()
                else -> 0xFFEFEFF4.toInt()
            }
            val fgColor = when {
                isPrimary -> 0xFFFFFFFF.toInt()
                isDark -> 0xFFF5F5F7.toInt()
                else -> 0xFF1C1C1E.toInt()
            }
            canvas.drawCircle(
                r,
                r,
                r,
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = bgColor
                },
            )
            val drawableRes = if (isPrimary) R.drawable.ic_action_check else R.drawable.ic_action_extend_clock
            ContextCompat.getDrawable(context, drawableRes)?.mutate()?.let { d ->
                d.setTint(fgColor)
                val inset = (sizePx * 0.27f).toInt()
                d.setBounds(inset, inset, sizePx - inset, sizePx - inset)
                d.draw(canvas)
            }
            bitmap
        }
        return Icon.createWithBitmap(bmp)
    }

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

    private fun getOrCreateSquircleBadge(
        context: Context,
        key: String,
        sizeDp: Int,
        topColor: Int,
        bottomColor: Int,
        drawableRes: Int,
    ): Bitmap {
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val sizePx = (sizeDp * density).toInt().coerceIn(72, 220)
        val cacheKey = "${key}_$sizePx"
        return cache.getOrPut(cacheKey) {
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val corner = sizePx * (12f / 44f)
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
            canvas.drawRoundRect(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), corner, corner, bgPaint)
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
