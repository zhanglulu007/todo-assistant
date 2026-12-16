package com.todoassistant.sync

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.TodoRepository
import com.todoassistant.platform.NetworkMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates all automatic M2 sync triggers (`docs/design.md` §5.4):
 * 1. Local data mutation (2s debounce)
 * 2. App foreground / background (`ProcessLifecycleOwner`) + WebSocket + paired-only UDP online listener
 * 3. Network connectivity change (Wi-Fi / VPN / IPv4 change, 1s debounce)
 * 4. Periodic 60-minute WorkManager scheduling (Wi-Fi unmetered by default, or CONNECTED with manual endpoint)
 */
@OptIn(FlowPreview::class)
@Singleton
class SyncTriggerCoordinator @Inject constructor(
    private val todoRepository: TodoRepository,
    private val syncEngine: SyncEngine,
    private val webSocketManager: SyncWebSocketManager,
    private val udpDiscoveryClient: UdpDiscoveryClient,
    private val networkMonitor: NetworkMonitor,
    private val workScheduler: SyncWorkScheduler,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val started = AtomicBoolean(false)
    private val appInForeground = AtomicBoolean(false)
    private var udpOnlineJob: Job? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        Log.i(TAG, "Starting automatic sync trigger coordinator")
        webSocketManager.ensurePeerObserverStarted()

        // 1. Local mutation trigger (2s debounce)
        appScope.launch {
            todoRepository.localMutationFlow
                .debounce(LOCAL_MUTATION_DEBOUNCE_MS)
                .collect {
                    if (syncEngine.isPaired()) {
                        syncEngine.syncNow("local_change")
                    }
                }
        }

        // 2. App foreground / background via ProcessLifecycleOwner (must attach on main thread)
        Handler(Looper.getMainLooper()).post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        appInForeground.set(true)
                        Log.i(TAG, "App foregrounded: enabling WS & paired sync triggers")
                        webSocketManager.onAppForegrounded()
                        appScope.launch {
                            if (syncEngine.isPaired()) {
                                startUdpOnlineListener()
                                syncEngine.syncNow("foreground")
                            } else {
                                stopUdpOnlineListener()
                            }
                        }
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        appInForeground.set(false)
                        Log.i(TAG, "App backgrounded: stopping WS & UDP listener")
                        webSocketManager.onAppBackgrounded()
                        stopUdpOnlineListener()
                    }
                },
            )
        }

        // 3. Network connectivity / Wi-Fi / VPN change (1s debounce)
        appScope.launch {
            networkMonitor.observeNetworkState()
                .map { state ->
                    NetworkSignature(
                        isConnected = state.isConnected,
                        isWifi = state.isWifi,
                        isVpn = state.isVpn,
                        localIpv4 = state.localIpv4,
                    )
                }
                .distinctUntilChanged()
                .drop(1)
                .filter { it.isConnected }
                .debounce(NETWORK_CHANGE_DEBOUNCE_MS)
                .collect { sig ->
                    if (syncEngine.isPaired()) {
                        Log.i(TAG, "Network changed (wifi=${sig.isWifi}, vpn=${sig.isVpn}, ip=${sig.localIpv4}); syncing")
                        webSocketManager.reconnectNow()
                        syncEngine.syncNow("network_change")
                    }
                }
        }

        // 4. Periodic WorkManager sync (60-min, unmetered unless manual/Tailscale endpoint configured)
        appScope.launch {
            syncEngine.peerFlow
                .map { peer ->
                    PeerSyncScheduleSpec(
                        paired = peer != null,
                        allowMetered = !peer?.manualEndpoint.isNullOrBlank(),
                    )
                }
                .distinctUntilChanged()
                .collect { spec ->
                    if (spec.paired) {
                        workScheduler.schedulePeriodicSync(allowMetered = spec.allowMetered)
                        if (appInForeground.get()) {
                            startUdpOnlineListener()
                        }
                    } else {
                        workScheduler.cancelPeriodicSync()
                        stopUdpOnlineListener()
                    }
                }
        }
    }

    @Synchronized
    private fun startUdpOnlineListener() {
        if (udpOnlineJob?.isActive == true) return
        udpOnlineJob = appScope.launch {
            var lastEndpointKey: String? = null
            var lastHandledAtMs = 0L

            udpDiscoveryClient.observeOnlineAnnouncements().collect { announcement ->
                val peer = syncEngine.getPrimaryPeerEntity() ?: return@collect
                if (announcement.serverDeviceId == peer.serverDeviceId) {
                    val endpoint = EndpointResolver.formatEndpoint(announcement.host, announcement.port)
                    val key = "${announcement.serverDeviceId}|$endpoint"
                    val nowMs = System.currentTimeMillis()
                    if (key == lastEndpointKey && (nowMs - lastHandledAtMs) < UDP_ONLINE_THROTTLE_MS) {
                        return@collect
                    }
                    lastEndpointKey = key
                    lastHandledAtMs = nowMs

                    Log.i(
                        TAG,
                        "Paired PC announced online @ $endpoint; syncing now",
                    )
                    syncEngine.recordOnlineEndpoint(
                        serverDeviceId = announcement.serverDeviceId,
                        host = announcement.host,
                        port = announcement.port,
                    )
                    webSocketManager.ensureConnected(endpoint)
                    syncEngine.syncNow("udp_online")
                }
            }
        }
    }

    @Synchronized
    private fun stopUdpOnlineListener() {
        udpOnlineJob?.cancel()
        udpOnlineJob = null
    }

    private data class NetworkSignature(
        val isConnected: Boolean,
        val isWifi: Boolean,
        val isVpn: Boolean,
        val localIpv4: String?,
    )

    private data class PeerSyncScheduleSpec(
        val paired: Boolean,
        val allowMetered: Boolean,
    )

    companion object {
        private const val TAG = "TodoSyncTriggers"
        private const val LOCAL_MUTATION_DEBOUNCE_MS = 2_000L
        private const val NETWORK_CHANGE_DEBOUNCE_MS = 1_000L
        private const val UDP_ONLINE_THROTTLE_MS = 3_000L
    }
}
