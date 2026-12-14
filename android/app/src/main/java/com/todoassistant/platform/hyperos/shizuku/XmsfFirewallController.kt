package com.todoassistant.platform.hyperos.shizuku

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.ResultReceiver
import android.util.Log
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.reminder.AlarmConstants
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

enum class XmsfBlockStrategy(val wireName: String, val labelZh: String, val descZh: String) {
    TRANSIENT_WINDOW(
        wireName = DevicePreferencesRepository.HYPER_ISLAND_STRATEGY_TRANSIENT,
        labelZh = "瞬时窗口（推荐）",
        descZh = "仅在超级岛投递/更新的约 450ms 内短暂阻断小米推送鉴权，随后立即恢复联网，最小化对 MiPush 的影响。",
    ),
    ACTIVE_SESSION(
        wireName = DevicePreferencesRepository.HYPER_ISLAND_STRATEGY_ACTIVE_SESSION,
        labelZh = "活跃期间阻断（兜底）",
        descZh = "仅当瞬时窗口在特定系统版本被回收时使用：活跃计时/强提醒期间阻断，结束后自动恢复。",
    );

    companion object {
        fun fromWireName(raw: String?): XmsfBlockStrategy = when (raw?.trim()?.lowercase()) {
            ACTIVE_SESSION.wireName -> ACTIVE_SESSION
            else -> TRANSIENT_WINDOW
        }
    }
}

data class XmsfNetworkStatus(
    val reachable: Boolean,
    val chain3Enabled: Boolean? = null,
    val xmsfAllowed: Boolean? = null,
    val detail: String = "未检测",
) {
    val isCurrentlyBlocked: Boolean
        get() = chain3Enabled == true && xmsfAllowed == false
}

data class XmsfWindowOutcome<T>(
    val usedShizukuFirewall: Boolean,
    val result: T,
    val error: String? = null,
)

interface XmsfFirewallTransport {
    suspend fun isReady(): Boolean
    suspend fun setChain3Enabled(enabled: Boolean): Boolean
    suspend fun getChain3Enabled(): Boolean?
    suspend fun setPackageNetworkingEnabled(packageName: String, enabled: Boolean): Boolean
    suspend fun getPackageNetworkingEnabled(packageName: String): Boolean?
}

interface XmsfBlockStateStore {
    fun wasBlockedByApp(): Boolean
    fun setBlockedByApp(blocked: Boolean)
}

/**
 * Phase 2: Rootless Shizuku firewall bridge for `com.xiaomi.xmsf` (`FIREWALL_CHAIN_OEM_DENY_3`).
 *
 * Primary transport uses `ShizukuBinderWrapper(SystemServiceHelper.getSystemService("connectivity"))`
 * with `IBinder.SHELL_COMMAND_TRANSACTION` (`_CMD`) so no child process is spawned, no hidden-API
 * reflection is needed, multi-user UIDs are resolved server-side by `ConnectivityService`, and the
 * exact `ConnectivityShellCommand` (`get/set-chain3-enabled`, `get/set-package-networking-enabled`)
 * completes in ~1–2ms over Binder IPC.
 *
 * IMPORTANT: `data.recycle()` and closing our local copy of the pipe write ends MUST happen
 * immediately after `transact()` and before awaiting `stdoutJob`/`stderrJob`, otherwise the Parcel
 * keeps `outPipe[1]`/`errPipe[1]` open and pipe reads stall until timeout.
 *
 * Secondary fallback reflects `IConnectivityManager` / `INetworkManagementService` for custom ROMs
 * where `ConnectivityShellCommand` is unavailable.
 */
@Singleton
class ShizukuConnectivityTransport @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shizukuAvailability: ShizukuAvailability,
) : XmsfFirewallTransport {

    override suspend fun isReady(): Boolean = shizukuAvailability.isReady()

    override suspend fun setChain3Enabled(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!shizukuAvailability.isReady()) return@withContext false
        val shellOk = runConnectivityShellCommand("set-chain3-enabled", enabled.toString())?.exitCode == 0
        if (shellOk) return@withContext true
        invokeDirectSetChain3(enabled)
    }

    override suspend fun getChain3Enabled(): Boolean? = withContext(Dispatchers.IO) {
        if (!shizukuAvailability.isReady()) return@withContext null
        val res = runConnectivityShellCommand("get-chain3-enabled")
        if (res != null && res.exitCode == 0) {
            parseChain3Enabled(res.stdout)?.let { return@withContext it }
        }
        invokeDirectGetChain3()
    }

    override suspend fun setPackageNetworkingEnabled(packageName: String, enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            if (!shizukuAvailability.isReady()) return@withContext false
            val shellOk = runConnectivityShellCommand(
                "set-package-networking-enabled",
                enabled.toString(),
                packageName,
            )?.exitCode == 0
            if (shellOk) return@withContext true
            invokeDirectSetUidRule(packageName, enabled)
        }

    override suspend fun getPackageNetworkingEnabled(packageName: String): Boolean? =
        withContext(Dispatchers.IO) {
            if (!shizukuAvailability.isReady()) return@withContext null
            val res = runConnectivityShellCommand("get-package-networking-enabled", packageName)
            if (res != null && res.exitCode == 0) {
                parsePackageNetworkingAllowed(res.stdout, packageName)?.let { return@withContext it }
            }
            invokeDirectGetUidRule(packageName)
        }

    private fun getConnectivityService(): Any? = runCatching {
        val raw = SystemServiceHelper.getSystemService(SERVICE_CONNECTIVITY) ?: return@runCatching null
        val stubClass = Class.forName("android.net.IConnectivityManager\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        asInterface.invoke(null, ShizukuBinderWrapper(raw))
    }.onFailure { err ->
        Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "SHIZUKU_CONN_SERVICE_FAIL err=${err.message}")
    }.getOrNull()

    private fun getNetworkManagementService(): Any? = runCatching {
        val raw = SystemServiceHelper.getSystemService(SERVICE_NETWORK_MANAGEMENT) ?: return@runCatching null
        val stubClass = Class.forName("android.os.INetworkManagementService\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        asInterface.invoke(null, ShizukuBinderWrapper(raw))
    }.getOrNull()

    private fun invokeDirectSetChain3(enabled: Boolean): Boolean {
        val connOk = runCatching {
            val service = getConnectivityService() ?: return@runCatching false
            val method = service.javaClass.getMethod(
                "setFirewallChainEnabled",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            method.invoke(service, FIREWALL_CHAIN_OEM_DENY_3, enabled)
            true
        }.onFailure { err ->
            Log.w(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "SHIZUKU_DIRECT_SET_CHAIN3_FAIL enabled=$enabled err=${err.cause?.message ?: err.message}",
            )
        }.getOrDefault(false)
        if (connOk) return true

        return runCatching {
            val service = getNetworkManagementService() ?: return@runCatching false
            val method = service.javaClass.getMethod(
                "setFirewallChainEnabled",
                Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
            method.invoke(service, FIREWALL_CHAIN_OEM_DENY_3, enabled)
            true
        }.getOrDefault(false)
    }

    private fun invokeDirectGetChain3(): Boolean? = runCatching {
        val service = getConnectivityService() ?: return@runCatching null
        val method = service.javaClass.getMethod(
            "getFirewallChainEnabled",
            Int::class.javaPrimitiveType,
        )
        method.invoke(service, FIREWALL_CHAIN_OEM_DENY_3) as? Boolean
    }.onFailure { err ->
        Log.w(
            AlarmConstants.LIVE_TIMER_LOG_TAG,
            "SHIZUKU_DIRECT_GET_CHAIN3_FAIL err=${err.cause?.message ?: err.message}",
        )
    }.getOrNull()

    private fun invokeDirectSetUidRule(packageName: String, allow: Boolean): Boolean {
        val uid = runCatching {
            context.packageManager.getPackageUid(packageName, 0)
        }.getOrNull() ?: return false
        val rule = if (allow) FIREWALL_RULE_ALLOW else FIREWALL_RULE_DENY

        val connOk = runCatching {
            val service = getConnectivityService() ?: return@runCatching false
            val method = service.javaClass.getMethod(
                "setUidFirewallRule",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            method.invoke(service, FIREWALL_CHAIN_OEM_DENY_3, uid, rule)
            true
        }.onFailure { err ->
            Log.w(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "SHIZUKU_DIRECT_SET_UID_FAIL pkg=$packageName uid=$uid allow=$allow err=${err.cause?.message ?: err.message}",
            )
        }.getOrDefault(false)
        if (connOk) return true

        return runCatching {
            val service = getNetworkManagementService() ?: return@runCatching false
            val method = service.javaClass.getMethod(
                "setFirewallUidRule",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            method.invoke(service, FIREWALL_CHAIN_OEM_DENY_3, uid, rule)
            true
        }.getOrDefault(false)
    }

    private fun invokeDirectGetUidRule(packageName: String): Boolean? {
        val uid = runCatching {
            context.packageManager.getPackageUid(packageName, 0)
        }.getOrNull() ?: return null

        val rawRule = runCatching {
            val service = getConnectivityService() ?: return@runCatching null
            val method = service.javaClass.getMethod(
                "getUidFirewallRule",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
            )
            method.invoke(service, FIREWALL_CHAIN_OEM_DENY_3, uid) as? Int
        }.onFailure { err ->
            Log.w(
                AlarmConstants.LIVE_TIMER_LOG_TAG,
                "SHIZUKU_DIRECT_GET_UID_FAIL pkg=$packageName uid=$uid err=${err.cause?.message ?: err.message}",
            )
        }.getOrNull() ?: return null

        return parseFirewallUidRuleAllowed(rawRule)
    }

    private data class ShellExecResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    private suspend fun runConnectivityShellCommand(vararg args: String): ShellExecResult? =
        withTimeoutOrNull(SHELL_FALLBACK_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                val rawBinder = runCatching {
                    SystemServiceHelper.getSystemService(SERVICE_CONNECTIVITY)
                }.getOrNull() ?: return@withContext null

                val wrappedBinder = runCatching { ShizukuBinderWrapper(rawBinder) }.getOrNull()
                    ?: return@withContext null

                val inPipe = ParcelFileDescriptor.createPipe()
                val outPipe = ParcelFileDescriptor.createPipe()
                val errPipe = ParcelFileDescriptor.createPipe()
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                val exitCodeDeferred = CompletableDeferred<Int>()
                var dataRecycled = false
                var replyRecycled = false

                val stdoutJob = async(Dispatchers.IO) { readPipeText(outPipe[0]) }
                val stderrJob = async(Dispatchers.IO) { readPipeText(errPipe[0]) }

                try {
                    runCatching { inPipe[1].close() }

                    val receiver = object : ResultReceiver(null) {
                        override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                            exitCodeDeferred.complete(resultCode)
                        }
                    }

                    data.writeFileDescriptor(inPipe[0].fileDescriptor)
                    data.writeFileDescriptor(outPipe[1].fileDescriptor)
                    data.writeFileDescriptor(errPipe[1].fileDescriptor)
                    data.writeStringArray(args)
                    data.writeStrongBinder(null)
                    receiver.writeToParcel(data, 0)

                    val transacted = wrappedBinder.transact(SHELL_COMMAND_TRANSACTION, data, reply, 0)
                    reply.readException()

                    // Recycle parcels & close remote-side write ends immediately so pipe readers see EOF.
                    data.recycle()
                    dataRecycled = true
                    reply.recycle()
                    replyRecycled = true
                    runCatching { inPipe[0].close() }
                    runCatching { outPipe[1].close() }
                    runCatching { errPipe[1].close() }

                    if (!transacted) {
                        stdoutJob.cancel()
                        stderrJob.cancel()
                        return@withContext null
                    }
                    val code = withTimeoutOrNull(SHELL_FALLBACK_TIMEOUT_MS) { exitCodeDeferred.await() } ?: -1
                    val outText = withTimeoutOrNull(500L) { stdoutJob.await() }.orEmpty().trim()
                    val errText = withTimeoutOrNull(500L) { stderrJob.await() }.orEmpty().trim()
                    ShellExecResult(exitCode = code, stdout = outText, stderr = errText)
                } catch (t: Throwable) {
                    Log.w(
                        AlarmConstants.LIVE_TIMER_LOG_TAG,
                        "SHIZUKU_CONNECTIVITY_CMD_FAIL args=${args.joinToString(" ")} err=${t.message}",
                    )
                    null
                } finally {
                    stdoutJob.cancel()
                    stderrJob.cancel()
                    if (!dataRecycled) data.recycle()
                    if (!replyRecycled) reply.recycle()
                    listOf(inPipe[0], inPipe[1], outPipe[0], outPipe[1], errPipe[0], errPipe[1]).forEach { fd ->
                        runCatching { fd.close() }
                    }
                }
            }
        }

    private fun readPipeText(pfd: ParcelFileDescriptor): String = runCatching {
        FileInputStream(pfd.fileDescriptor).bufferedReader(Charsets.UTF_8).use { reader ->
            reader.readText()
        }
    }.getOrDefault("")

    companion object {
        private const val SERVICE_CONNECTIVITY = "connectivity"
        private const val SERVICE_NETWORK_MANAGEMENT = "network_management"
        private const val SHELL_COMMAND_TRANSACTION = ('_'.code shl 24) or ('C'.code shl 16) or ('M'.code shl 8) or 'D'.code
        private const val FIREWALL_CHAIN_OEM_DENY_3 = 9
        private const val FIREWALL_RULE_DEFAULT = 0
        private const val FIREWALL_RULE_ALLOW = 1
        private const val FIREWALL_RULE_DENY = 2
        private const val SHELL_FALLBACK_TIMEOUT_MS = 1_500L

        internal fun parseFirewallUidRuleAllowed(rule: Int): Boolean? = when (rule) {
            FIREWALL_RULE_DENY -> false
            FIREWALL_RULE_ALLOW, FIREWALL_RULE_DEFAULT -> true
            else -> null
        }

        internal fun parseChain3Enabled(rawOutput: String): Boolean? {
            val text = rawOutput.trim().lowercase()
            return when {
                text.contains("enabled") || text == "true" -> true
                text.contains("disabled") || text == "false" -> false
                else -> null
            }
        }

        internal fun parsePackageNetworkingAllowed(rawOutput: String, packageName: String): Boolean? {
            val lines = rawOutput.lineSequence().map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val targetPrefix = "${packageName.lowercase()}:"
            val matching = lines.firstOrNull { it.startsWith(targetPrefix) } ?: lines.firstOrNull() ?: return null
            val tail = matching.substringAfter(':', matching).trim()
            return when {
                tail.contains("deny") || tail == "false" -> false
                tail.contains("allow") || tail == "true" -> true
                else -> null
            }
        }
    }
}

/**
 * Coordinates safe transient-window or active-session blocking of `com.xiaomi.xmsf` networking
 * via Shizuku so HyperOS CN FocusPlugin fails open (`onAuthSuccess`) for our own `param_v2`
 * Super Island notifications, while guaranteeing automatic recovery so `xmsf` is never left offline.
 */
@Singleton
class XmsfFirewallController internal constructor(
    private val transport: XmsfFirewallTransport,
    private val stateStore: XmsfBlockStateStore,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
) {
    @Inject
    constructor(
        transport: ShizukuConnectivityTransport,
        preferencesRepository: DevicePreferencesRepository,
    ) : this(
        transport = transport,
        stateStore = object : XmsfBlockStateStore {
            override fun wasBlockedByApp(): Boolean = preferencesRepository.wasXmsfBlockedByApp()
            override fun setBlockedByApp(blocked: Boolean) = preferencesRepository.setXmsfBlockedByAppSync(blocked)
        },
    )

    private val firewallMutex = Mutex()
    private val activeSessionBlocked = AtomicBoolean(false)
    private val chain3WasPreEnabled = AtomicBoolean(false)

    suspend fun isAvailable(): Boolean = runCatching { transport.isReady() }.getOrDefault(false)

    /**
     * Runs [postWithParamV2] inside a guarded `xmsf` firewall window when Shizuku is ready;
     * otherwise immediately executes [postFallbackPathB] so notifications are never delayed or dropped.
     */
    suspend fun <T> postWithGuard(
        strategy: XmsfBlockStrategy = XmsfBlockStrategy.TRANSIENT_WINDOW,
        windowMs: Long = DEFAULT_TRANSIENT_WINDOW_MS,
        postWithParamV2: suspend () -> T,
        postFallbackPathB: suspend () -> T,
    ): XmsfWindowOutcome<T> {
        if (!isAvailable()) {
            return XmsfWindowOutcome(
                usedShizukuFirewall = false,
                result = postFallbackPathB(),
                error = "shizuku_not_ready",
            )
        }

        return firewallMutex.withLock {
            if (!isAvailable()) {
                return@withLock XmsfWindowOutcome(
                    usedShizukuFirewall = false,
                    result = postFallbackPathB(),
                    error = "shizuku_lost",
                )
            }

            val alreadyBlockingSession = activeSessionBlocked.get()
            var acquiredBlock = alreadyBlockingSession
            var restored = false

            try {
                if (!alreadyBlockingSession) {
                    val prevChain3 = runCatching {
                        withTimeout(OP_TIMEOUT_MS) { transport.getChain3Enabled() }
                    }.getOrNull() ?: false
                    chain3WasPreEnabled.set(prevChain3)

                    stateStore.setBlockedByApp(true)
                    val chainOk = withTimeout(OP_TIMEOUT_MS) { transport.setChain3Enabled(true) }
                    val denyOk = if (chainOk) {
                        withTimeout(OP_TIMEOUT_MS) {
                            transport.setPackageNetworkingEnabled(XMSF_PACKAGE, false)
                        }
                    } else {
                        false
                    }
                    if (!chainOk || !denyOk) {
                        restoreLocked(forceDisableChain3 = !prevChain3)
                        restored = true
                        return@withLock XmsfWindowOutcome(
                            usedShizukuFirewall = false,
                            result = postFallbackPathB(),
                            error = "firewall_enable_failed",
                        )
                    }
                    acquiredBlock = true
                }

                val posted = postWithParamV2()

                if (strategy == XmsfBlockStrategy.ACTIVE_SESSION) {
                    activeSessionBlocked.set(true)
                } else {
                    delayFn(windowMs.coerceIn(MIN_TRANSIENT_WINDOW_MS, MAX_TRANSIENT_WINDOW_MS))
                }

                XmsfWindowOutcome(
                    usedShizukuFirewall = true,
                    result = posted,
                )
            } catch (ce: CancellationException) {
                if (acquiredBlock && !restored && strategy == XmsfBlockStrategy.TRANSIENT_WINDOW) {
                    withContext(NonCancellable) {
                        restoreLocked(forceDisableChain3 = !chain3WasPreEnabled.get())
                        restored = true
                    }
                }
                throw ce
            } catch (t: Throwable) {
                Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "XMSF_WINDOW_ERROR err=${t.message}")
                if (acquiredBlock && !restored && strategy == XmsfBlockStrategy.TRANSIENT_WINDOW) {
                    withContext(NonCancellable) {
                        restoreLocked(forceDisableChain3 = !chain3WasPreEnabled.get())
                        restored = true
                    }
                }
                XmsfWindowOutcome(
                    usedShizukuFirewall = false,
                    result = postFallbackPathB(),
                    error = t.message ?: t.javaClass.simpleName,
                )
            } finally {
                if (acquiredBlock && !restored && strategy == XmsfBlockStrategy.TRANSIENT_WINDOW) {
                    withContext(NonCancellable) {
                        restoreLocked(forceDisableChain3 = !chain3WasPreEnabled.get())
                        restored = true
                    }
                }
            }
        }
    }

    /**
     * Releases any active-session block or recovers from an unexpected mid-window crash on startup.
     */
    suspend fun releaseActiveSessionIfNeeded(): Boolean = firewallMutex.withLock {
        val shouldRestore = activeSessionBlocked.get() || stateStore.wasBlockedByApp()
        if (!shouldRestore) return@withLock true
        if (!isAvailable()) {
            Log.w(AlarmConstants.LIVE_TIMER_LOG_TAG, "XMSF_RECOVER_DEFERRED shizuku_not_ready")
            return@withLock false
        }
        restoreLocked(forceDisableChain3 = !chain3WasPreEnabled.get())
    }

    /**
     * User-triggered emergency recovery button: unconditionally allows `com.xiaomi.xmsf` networking
     * and disables chain3 if our app enabled it (or if xmsf was the blocked target), then re-reads status.
     */
    suspend fun emergencyRestoreXmsf(): XmsfNetworkStatus = firewallMutex.withLock {
        if (!isAvailable()) {
            return@withLock XmsfNetworkStatus(
                reachable = false,
                detail = "Shizuku 未就绪，无法通过应用恢复（如曾手动阻断，可在电脑运行 adb shell cmd connectivity set-package-networking-enabled true com.xiaomi.xmsf）",
            )
        }
        val restored = restoreLocked(forceDisableChain3 = true)
        val status = inspectStatusLocked()
        if (!restored && status.isCurrentlyBlocked) {
            status.copy(detail = "恢复命令未生效：${status.detail}")
        } else {
            status
        }
    }

    suspend fun inspectStatus(): XmsfNetworkStatus = firewallMutex.withLock {
        inspectStatusLocked()
    }

    private suspend fun inspectStatusLocked(): XmsfNetworkStatus {
        if (!isAvailable()) {
            return XmsfNetworkStatus(
                reachable = false,
                detail = "Shizuku 未就绪（未检测）",
            )
        }
        val chain3 = runCatching { withTimeout(OP_TIMEOUT_MS) { transport.getChain3Enabled() } }.getOrNull()
        val allowed = runCatching {
            withTimeout(OP_TIMEOUT_MS) { transport.getPackageNetworkingEnabled(XMSF_PACKAGE) }
        }.getOrNull()

        val detail = when {
            chain3 == true && allowed == false -> "已阻断（chain3=开, xmsf=deny）"
            allowed == true && chain3 == false -> "正常允许联网（chain3=关, xmsf=allow）"
            allowed == true -> "正常允许联网（xmsf=allow）"
            allowed == false && chain3 == false -> "正常允许联网（chain3=关，规则未生效）"
            else -> "无法读取连接防火墙状态"
        }
        return XmsfNetworkStatus(
            reachable = chain3 != null || allowed != null,
            chain3Enabled = chain3,
            xmsfAllowed = allowed,
            detail = detail,
        )
    }

    private suspend fun restoreLocked(forceDisableChain3: Boolean): Boolean {
        val allowOk = runCatching {
            withTimeout(OP_TIMEOUT_MS) {
                transport.setPackageNetworkingEnabled(XMSF_PACKAGE, true)
            }
        }.getOrDefault(false)
        val chainOk = if (forceDisableChain3) {
            runCatching {
                withTimeout(OP_TIMEOUT_MS) {
                    transport.setChain3Enabled(false)
                }
            }.getOrDefault(false)
        } else {
            true
        }
        if (allowOk) {
            activeSessionBlocked.set(false)
            stateStore.setBlockedByApp(false)
        }
        Log.i(
            AlarmConstants.LIVE_TIMER_LOG_TAG,
            "XMSF_RESTORE allowOk=$allowOk chainOff=$forceDisableChain3 chainOk=$chainOk",
        )
        return allowOk && chainOk
    }

    companion object {
        const val XMSF_PACKAGE = "com.xiaomi.xmsf"
        const val DEFAULT_TRANSIENT_WINDOW_MS = 450L
        private const val MIN_TRANSIENT_WINDOW_MS = 200L
        private const val MAX_TRANSIENT_WINDOW_MS = 2_000L
        private const val OP_TIMEOUT_MS = 3_000L
    }
}
