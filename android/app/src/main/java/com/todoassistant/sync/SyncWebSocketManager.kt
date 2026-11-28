package com.todoassistant.sync

import android.util.Log
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.SecretStorage
import com.todoassistant.data.local.SyncPeerEntity
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.SyncProtocolJson
import com.todoassistant.domain.WsClientMessage
import com.todoassistant.domain.WsServerMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Maintains an authenticated WebSocket (`GET /api/v1/ws`) to the paired Windows sync server
 * while the Android app is in the foreground, providing near-instant bidirectional push updates.
 */
@Singleton
class SyncWebSocketManager @Inject constructor(
    private val syncEngine: SyncEngine,
    private val secretStorage: SecretStorage,
    private val preferencesRepository: DevicePreferencesRepository,
    private val syncApiClient: SyncApiClient,
    private val endpointResolver: EndpointResolver,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val isForeground = AtomicBoolean(false)
    private val peerObserverStarted = AtomicBoolean(false)

    private var connectionLoopJob: Job? = null
    private var activeWebSocket: WebSocket? = null
    private var activeEndpoint: String? = null
    private var heartbeatJob: Job? = null

    fun ensurePeerObserverStarted() {
        if (!peerObserverStarted.compareAndSet(false, true)) return
        appScope.launch {
            syncEngine.peerFlow
                .distinctUntilChangedBy { peer ->
                    peer?.let { "${it.serverDeviceId}|${it.manualEndpoint}|${it.lastKnownEndpoint}" }
                }
                .collect { peer ->
                    if (peer == null) {
                        stopConnectionLocked("unpaired")
                    } else if (isForeground.get()) {
                        restartConnectionLoop()
                    }
                }
        }
    }

    fun onAppForegrounded() {
        ensurePeerObserverStarted()
        isForeground.set(true)
        restartConnectionLoop()
    }

    fun onAppBackgrounded() {
        isForeground.set(false)
        stopConnectionLocked("background")
    }

    fun reconnectNow() {
        if (!isForeground.get()) return
        restartConnectionLoop()
    }

    @Synchronized
    fun ensureConnected(targetEndpoint: String? = null) {
        if (!isForeground.get()) return
        if (syncEngine.uiState.value.wsConnected &&
            activeWebSocket != null &&
            (targetEndpoint == null || targetEndpoint == activeEndpoint)
        ) {
            return
        }
        restartConnectionLoop()
    }

    @Synchronized
    private fun restartConnectionLoop() {
        stopConnectionLocked("reconnect")
        if (!isForeground.get()) return
        connectionLoopJob = appScope.launch(Dispatchers.IO) {
            runConnectionLoop()
        }
    }

    @Synchronized
    private fun stopConnectionLocked(reason: String) {
        connectionLoopJob?.cancel()
        connectionLoopJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        activeWebSocket?.close(1000, reason)
        activeWebSocket = null
        activeEndpoint = null
        syncEngine.setWsConnected(false)
    }

    private suspend fun runConnectionLoop() {
        var backoffMs = INITIAL_BACKOFF_MS

        while (appScope.isActive && isForeground.get()) {
            val peerEntity = syncEngine.getPrimaryPeerEntity() ?: break
            val peer = peerEntity.toDomain()

            val target = resolveEndpointForWs(peerEntity)
            if (target == null) {
                syncEngine.setWsConnected(false)
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }

            val (host, port) = target
            val formattedEndpoint = EndpointResolver.formatEndpoint(host, port)
            val closedSignal = CompletableDeferred<Boolean>()
            val openedOk = AtomicBoolean(false)

            val myDeviceId = runCatching { preferencesRepository.getOrCreateDeviceId() }.getOrNull() ?: break
            val sharedSecret = runCatching { secretStorage.decryptSecret(peerEntity.encryptedSecret) }.getOrNull() ?: break

            Log.i(TAG, "WS connecting to $host:$port (${peer.serverDeviceName})")
            val ws = syncApiClient.openWebSocket(
                host = host,
                port = port,
                deviceId = myDeviceId,
                sharedSecret = sharedSecret,
                listener = object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        openedOk.set(true)
                        if (activeWebSocket === webSocket) {
                            activeEndpoint = formattedEndpoint
                            syncEngine.setWsConnected(true)
                        }
                        Log.i(TAG, "WS connected to $host:$port")
                        startHeartbeat(webSocket)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        handleIncomingText(text, myDeviceId)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        Log.i(TAG, "WS closed code=$code reason=$reason")
                        if (activeWebSocket === webSocket) {
                            activeEndpoint = null
                            syncEngine.setWsConnected(false)
                            heartbeatJob?.cancel()
                        }
                        closedSignal.complete(openedOk.get())
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Log.w(TAG, "WS failure: ${t.message} (http=${response?.code})")
                        if (activeWebSocket === webSocket) {
                            activeEndpoint = null
                            syncEngine.setWsConnected(false)
                            heartbeatJob?.cancel()
                        }
                        closedSignal.complete(openedOk.get())
                    }
                },
            )
            activeWebSocket = ws
            activeEndpoint = formattedEndpoint

            val wasConnected = try {
                closedSignal.await()
            } finally {
                if (activeWebSocket === ws) {
                    heartbeatJob?.cancel()
                    heartbeatJob = null
                    activeWebSocket = null
                    activeEndpoint = null
                    syncEngine.setWsConnected(false)
                }
            }

            if (!isForeground.get()) break

            backoffMs = if (wasConnected) {
                INITIAL_BACKOFF_MS
            } else {
                (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
            }
            delay(backoffMs)
        }
    }

    private fun startHeartbeat(webSocket: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = appScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_MS)
                val pingJson = SyncProtocolJson.json.encodeToString(
                    WsClientMessage.serializer(),
                    WsClientMessage(type = "ping", atMs = System.currentTimeMillis()),
                )
                val sent = runCatching { webSocket.send(pingJson) }.getOrDefault(false)
                if (!sent) break
            }
        }
    }

    private fun handleIncomingText(text: String, myDeviceId: String) {
        val msg = runCatching {
            SyncProtocolJson.json.decodeFromString(WsServerMessage.serializer(), text)
        }.getOrNull() ?: return

        when (msg.type) {
            "hello" -> {
                appScope.launch {
                    val peer = syncEngine.getPrimaryPeerEntity() ?: return@launch
                    val serverSeq = msg.serverSeq ?: return@launch
                    if (serverSeq > peer.lastPulledServerSeq) {
                        Log.i(TAG, "WS hello serverSeq=$serverSeq > local=${peer.lastPulledServerSeq}; syncing")
                        syncEngine.syncNow("ws_hello")
                    }
                }
            }

            "data_changed" -> {
                if (msg.originDeviceId == myDeviceId) return
                appScope.launch {
                    val peer = syncEngine.getPrimaryPeerEntity() ?: return@launch
                    val serverSeq = msg.serverSeq
                    if (serverSeq == null || serverSeq > peer.lastPulledServerSeq) {
                        Log.i(TAG, "WS data_changed serverSeq=$serverSeq origin=${msg.originDeviceId}; syncing")
                        syncEngine.syncNow("ws_push")
                    }
                }
            }

            "pong" -> {
                Log.d(TAG, "WS pong serverTime=${msg.serverTime}")
            }
        }
    }

    private suspend fun resolveEndpointForWs(peerEntity: SyncPeerEntity): Pair<String, Int>? {
        val peer = peerEntity.toDomain()
        val fast = endpointResolver.resolveFastEndpoints(peer)
        if (fast.isNotEmpty()) return fast.first()
        val discovered = endpointResolver.resolveDiscoveredEndpoints(peer.serverDeviceId)
        return discovered.firstOrNull()
    }

    companion object {
        private const val TAG = "TodoSyncWs"
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val INITIAL_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
