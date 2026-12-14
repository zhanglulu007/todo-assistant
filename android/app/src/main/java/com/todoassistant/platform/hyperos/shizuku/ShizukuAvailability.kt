package com.todoassistant.platform.hyperos.shizuku

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import com.todoassistant.reminder.AlarmConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

enum class ShizukuState(val labelZh: String) {
    NOT_INSTALLED("未安装"),
    NOT_RUNNING("未启动"),
    UNAUTHORIZED("未授权"),
    READY("已就绪"),
}

data class ShizukuStatusSnapshot(
    val state: ShizukuState = ShizukuState.NOT_INSTALLED,
    val uid: Int? = null,
    val version: Int? = null,
    val detail: String = "未检测到 Shizuku，自动使用标准实时活动",
) {
    val isReady: Boolean
        get() = state == ShizukuState.READY
}

/**
 * Phase 2: Safe, zero-crash wrapper around Shizuku binder lifecycle & permission status.
 * Never throws when Shizuku is absent, stopped, or revoked.
 */
@Singleton
class ShizukuAvailability @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val listenersRegistered = AtomicBoolean(false)
    private val _snapshot = MutableStateFlow(ShizukuStatusSnapshot())
    val snapshot: StateFlow<ShizukuStatusSnapshot> = _snapshot.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refresh()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        refresh()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
            refresh()
        }
    }

    fun start() {
        if (listenersRegistered.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }.onFailure { err ->
                Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "SHIZUKU_LISTENERS_SKIP err=${err.message}")
            }
        }
        refresh()
    }

    fun isShizukuAppInstalled(): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun refresh(): ShizukuStatusSnapshot {
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val installed = isShizukuAppInstalled()
        val preV11 = if (binderAlive) {
            runCatching { Shizuku.isPreV11() }.getOrDefault(true)
        } else {
            false
        }
        val granted = if (binderAlive && !preV11) {
            runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else {
            false
        }
        val uid = if (binderAlive) runCatching { Shizuku.getUid() }.getOrNull() else null
        val version = if (binderAlive) runCatching { Shizuku.getVersion() }.getOrNull() else null

        val snap = resolveSnapshot(
            installed = installed,
            binderAlive = binderAlive,
            preV11 = preV11,
            permissionGranted = granted,
            uid = uid,
            version = version,
        )
        _snapshot.value = snap
        return snap
    }

    fun isReady(): Boolean = refresh().isReady

    fun requestPermission(): Boolean {
        val snap = refresh()
        if (snap.state == ShizukuState.READY) return true
        if (snap.state != ShizukuState.UNAUTHORIZED) return false
        return runCatching {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    fun createLaunchShizukuIntent(): Intent? = runCatching {
        context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }.getOrNull()

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 1042

        internal fun resolveSnapshot(
            installed: Boolean,
            binderAlive: Boolean,
            preV11: Boolean,
            permissionGranted: Boolean,
            uid: Int?,
            version: Int?,
        ): ShizukuStatusSnapshot = when {
            !binderAlive && !installed -> ShizukuStatusSnapshot(
                state = ShizukuState.NOT_INSTALLED,
                detail = "未安装 Shizuku（免 Root 无线调试工具），将自动使用标准实时活动",
            )

            !binderAlive -> ShizukuStatusSnapshot(
                state = ShizukuState.NOT_RUNNING,
                detail = "Shizuku 服务未启动（重启手机后需通过无线调试重新激活），当前自动回退标准实时活动",
            )

            preV11 -> ShizukuStatusSnapshot(
                state = ShizukuState.UNAUTHORIZED,
                uid = uid,
                version = version,
                detail = "检测到旧版 Shizuku（< v11），请升级至最新 Shizuku 后重试",
            )

            !permissionGranted -> ShizukuStatusSnapshot(
                state = ShizukuState.UNAUTHORIZED,
                uid = uid,
                version = version,
                detail = "Shizuku 已运行，但尚未授予待办助手权限；点击「申请授权」启用私有超级岛增强",
            )

            else -> {
                val roleLabel = when (uid) {
                    0 -> "Root (UID 0)"
                    2000 -> "ADB Shell (UID 2000)"
                    else -> uid?.let { "UID $it" } ?: "已授权"
                }
                val verLabel = version?.let { " · v$it" }.orEmpty()
                ShizukuStatusSnapshot(
                    state = ShizukuState.READY,
                    uid = uid,
                    version = version,
                    detail = "Shizuku 已就绪（$roleLabel$verLabel）",
                )
            }
        }
    }
}
