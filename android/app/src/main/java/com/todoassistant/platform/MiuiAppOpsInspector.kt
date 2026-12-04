package com.todoassistant.platform

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

enum class MiuiOpState {
    ALLOWED,
    DENIED,
    UNAVAILABLE,
}

/**
 * T-B3 / SP-5: Reflection-based real-time inspection of Xiaomi/HyperOS private AppOps
 * (`10008` Autostart, `10020` Lockscreen Display, `10021` Background Popup, `10033` Focus Notification).
 * Verified on Xiaomi 15 (Android 17 / HyperOS 4.0) with zero special permissions required.
 * Gracefully returns [MiuiOpState.UNAVAILABLE] if reflection fails on non-MIUI or future ROMs.
 */
object MiuiAppOpsInspector {

    const val OP_AUTO_START = 10008
    const val OP_SHOW_WHEN_LOCKED = 10020
    const val OP_BACKGROUND_START_ACTIVITY = 10021
    const val OP_FOCUS_NOTIFICATION = 10033

    fun checkOp(context: Context, opCode: Int): MiuiOpState {
        return runCatching {
            val aom = context.getSystemService(AppOpsManager::class.java) ?: return MiuiOpState.UNAVAILABLE
            val method = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java,
            )
            val mode = method.invoke(aom, opCode, Process.myUid(), context.packageName) as? Int
                ?: return MiuiOpState.UNAVAILABLE
            mapAppOpMode(mode)
        }.getOrDefault(MiuiOpState.UNAVAILABLE)
    }

    /** Pure mapping helper (unit-tested in `ReliabilityInspectorTest`). */
    fun mapAppOpMode(mode: Int): MiuiOpState = when (mode) {
        AppOpsManager.MODE_ALLOWED -> MiuiOpState.ALLOWED
        AppOpsManager.MODE_IGNORED,
        AppOpsManager.MODE_ERRORED,
        AppOpsManager.MODE_DEFAULT,
        -> MiuiOpState.DENIED

        else -> MiuiOpState.UNAVAILABLE
    }
}
