package com.todoassistant.platform.hyperos

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

enum class HyperIslandStatus(val labelZh: String) {
    SUPPORTED("支持"),
    UNAUTHORIZED("未获系统授权"),
    UNSUPPORTED("系统不支持"),
}

data class HyperIslandCapability(
    val status: HyperIslandStatus,
    val protocolVersion: Int,
    val supportDynamicIsland: Boolean,
    val canShowFocus: Boolean,
    val detail: String,
    val checkedAtMs: Long,
) {
    val isAvailable: Boolean
        get() = status == HyperIslandStatus.SUPPORTED
}

/**
 * T-B4 / 01 §6.2: Detects HyperOS Super Island (Focus Notification param_v2) availability
 * in-process with 10-minute caching and graceful fallback on non-HyperOS or unauthorized builds.
 */
object HyperIslandSupport {
    private const val CACHE_TTL_MS = 10L * 60_000L
    private const val FOCUS_AUTHORITY = "content://miui.statusbar.notification.public"
    private val cachedRef = AtomicReference<HyperIslandCapability?>(null)

    fun protocolVersion(context: Context): Int = runCatching {
        Settings.System.getInt(context.contentResolver, "notification_focus_protocol", 0)
    }.getOrDefault(0)

    fun supportsDynamicIsland(context: Context): Boolean = runCatching {
        Settings.System.getInt(context.contentResolver, "support_dynamic_island", 0) == 1
    }.getOrDefault(false)

    fun canShowFocus(context: Context): Boolean = runCatching {
        val extras = Bundle().apply {
            putString("package", context.packageName)
        }
        val result = context.contentResolver.call(
            Uri.parse(FOCUS_AUTHORITY),
            "canShowFocus",
            null,
            extras,
        )
        result?.getBoolean("canShowFocus", false) == true
    }.getOrDefault(false)

    fun inspect(
        context: Context,
        forceRefresh: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): HyperIslandCapability {
        val existing = cachedRef.get()
        if (!forceRefresh && existing != null && (nowMs - existing.checkedAtMs) < CACHE_TTL_MS) {
            return existing
        }

        val proto = protocolVersion(context)
        val islandFlag = supportsDynamicIsland(context)
        val canFocus = if (proto >= 3) canShowFocus(context) else false

        val (status, detail) = when {
            proto < 3 -> HyperIslandStatus.UNSUPPORTED to "当前系统未启用 HyperOS 超级岛协议（将使用标准实时活动）"
            canFocus -> HyperIslandStatus.SUPPORTED to "HyperOS 超级岛已就绪（协议 v$proto）"
            else -> HyperIslandStatus.UNAUTHORIZED to "系统支持超级岛（协议 v$proto），但应用未获焦点通知授权，已自动降级为标准实时活动"
        }

        val cap = HyperIslandCapability(
            status = status,
            protocolVersion = proto,
            supportDynamicIsland = islandFlag,
            canShowFocus = canFocus,
            detail = detail,
            checkedAtMs = nowMs,
        )
        cachedRef.set(cap)
        return cap
    }

    fun isXiaomiHyperOs(): Boolean {
        val mfr = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
        val brand = Build.BRAND.orEmpty().lowercase(Locale.ROOT)
        return mfr in XIAOMI_BRANDS || brand in XIAOMI_BRANDS
    }

    /**
     * P0-2: HyperOS 3/4's Flutter-bridged launcher (`com.miui.home`) miscomputes `RemoteViews`
     * countdown `Chronometer` bases (displaying `elapsedRealtime + remaining` ~100h+) and
     * re-inflates the entire widget every second. Fall back to minute-level native Glance text
     * refreshed on minute boundaries via `TimerProgressScheduler`.
     */
    fun usesStaticWidgetTimerCountdown(context: Context): Boolean {
        if (!isXiaomiHyperOs()) return false
        return Build.VERSION.SDK_INT >= 35 || protocolVersion(context) >= 3
    }

    fun clearCache() {
        cachedRef.set(null)
    }

    private val XIAOMI_BRANDS = setOf("xiaomi", "redmi", "poco")
}
