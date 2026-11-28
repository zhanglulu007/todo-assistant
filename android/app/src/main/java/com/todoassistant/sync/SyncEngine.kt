package com.todoassistant.sync

import android.util.Log
import androidx.room.withTransaction
import com.todoassistant.data.ApplicationScope
import com.todoassistant.data.SecretStorage
import com.todoassistant.data.TodoRepository
import com.todoassistant.data.local.SyncPeerDao
import com.todoassistant.data.local.SyncPeerEntity
import com.todoassistant.data.local.TodoDatabase
import com.todoassistant.data.preferences.DevicePreferencesRepository
import com.todoassistant.domain.PairRequest
import com.todoassistant.domain.PairingUri
import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.SyncPeer
import com.todoassistant.domain.SyncPullRequest
import com.todoassistant.domain.SyncPullResponse
import com.todoassistant.domain.SyncPushRequest
import com.todoassistant.domain.SyncUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SyncResult {
    data object NotPaired : SyncResult
    data class Success(
        val pulledApplied: Int,
        val pushedApplied: Int,
        val digestMatched: Boolean,
        val localDigest: String,
        val endpoint: String,
        val summary: String,
    ) : SyncResult

    data class Failure(
        val message: String,
        val cause: Throwable? = null,
    ) : SyncResult
}

private data class SyncRuntimeState(
    val wsConnected: Boolean = false,
    val isSyncing: Boolean = false,
    val lastSyncSummary: String? = null,
)

@Singleton
class SyncEngine @Inject constructor(
    private val database: TodoDatabase,
    private val todoRepository: TodoRepository,
    private val syncPeerDao: SyncPeerDao,
    private val secretStorage: SecretStorage,
    private val preferencesRepository: DevicePreferencesRepository,
    private val syncApiClient: SyncApiClient,
    private val endpointResolver: EndpointResolver,
    private val workScheduler: SyncWorkScheduler,
    @ApplicationScope private val appScope: CoroutineScope,
) {
    private val syncMutex = Mutex()
    private val runtimeState = MutableStateFlow(SyncRuntimeState())

    val peerFlow: Flow<SyncPeerEntity?> = syncPeerDao.observePrimaryPeer()

    val uiState: StateFlow<SyncUiState> = combine(
        peerFlow,
        runtimeState,
    ) { peer, runtime ->
        if (peer == null) {
            SyncUiState(
                isPaired = false,
                wsConnected = false,
                isSyncing = runtime.isSyncing,
            )
        } else {
            SyncUiState(
                isPaired = true,
                serverDeviceId = peer.serverDeviceId,
                serverDeviceName = peer.serverDeviceName,
                lastKnownEndpoint = peer.lastKnownEndpoint,
                manualEndpoint = peer.manualEndpoint,
                wsConnected = runtime.wsConnected,
                isSyncing = runtime.isSyncing,
                lastSyncAtMs = peer.lastSyncAtMs,
                lastSyncStatus = peer.lastSyncStatus,
                lastSyncSummary = runtime.lastSyncSummary,
                lastError = peer.lastSyncError,
            )
        }
    }.stateIn(
        scope = appScope,
        started = SharingStarted.Eagerly,
        initialValue = SyncUiState(),
    )

    fun setWsConnected(connected: Boolean) {
        runtimeState.update { it.copy(wsConnected = connected) }
    }

    suspend fun isPaired(): Boolean = syncPeerDao.getPrimaryPeer() != null

    suspend fun getPrimaryPeerEntity(): SyncPeerEntity? = syncPeerDao.getPrimaryPeer()

    suspend fun recordOnlineEndpoint(serverDeviceId: String, host: String, port: Int) {
        val peer = syncPeerDao.getPrimaryPeer() ?: return
        if (peer.serverDeviceId != serverDeviceId) return
        val formatted = EndpointResolver.formatEndpoint(host, port)
        if (peer.lastKnownEndpoint != formatted) {
            syncPeerDao.updateLastKnownEndpoint(serverDeviceId, formatted)
        }
    }

    suspend fun pairFromUri(rawUri: String): Result<SyncPeer> = runCatching {
        val uri = PairingUri.parse(rawUri)
        val secretBytes = uri.secretBytes()
        val myDeviceId = preferencesRepository.getOrCreateDeviceId()
        val myDeviceName = preferencesRepository.deviceName

        runtimeState.update { it.copy(isSyncing = true) }
        try {
            val pairReq = PairRequest(
                pairingToken = uri.token,
                deviceId = myDeviceId,
                deviceName = myDeviceName,
                platform = "android",
            )

            var pairedEndpoint: String? = null
            var pairRespServerName = uri.serverDeviceName
            var lastError: Throwable? = null

            for (host in uri.hosts) {
                try {
                    val resp = syncApiClient.pair(
                        host = host,
                        port = uri.port,
                        deviceId = myDeviceId,
                        sharedSecret = secretBytes,
                        request = pairReq,
                    )
                    if (!resp.paired) {
                        throw SyncAuthException("pair_rejected", "电脑拒绝了配对请求")
                    }
                    if (resp.serverDeviceId != uri.serverDeviceId) {
                        throw SyncAuthException("server_id_mismatch", "电脑设备 ID 与配对码不匹配")
                    }
                    pairedEndpoint = EndpointResolver.formatEndpoint(host, uri.port)
                    if (resp.serverDeviceName.isNotBlank()) {
                        pairRespServerName = resp.serverDeviceName
                    }
                    break
                } catch (e: SyncClockSkewException) {
                    throw e
                } catch (e: SyncAuthException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "PAIR_HOST_FAILED host=$host:${uri.port} err=${t.message}")
                }
            }

            val endpoint = pairedEndpoint
                ?: throw IOException(
                    "无法连接配对码中的电脑地址 (${uri.hosts.joinToString(", ")}:${uri.port})，请确认手机与电脑在同一局域网且防火墙放行端口 ${uri.port}",
                    lastError,
                )

            val encryptedSecret = secretStorage.encryptSecret(secretBytes)
            val nowMs = System.currentTimeMillis()
            val entity = SyncPeerEntity(
                serverDeviceId = uri.serverDeviceId,
                serverDeviceName = pairRespServerName,
                encryptedSecret = encryptedSecret,
                lastKnownEndpoint = endpoint,
                manualEndpoint = null,
                lastPulledServerSeq = 0L,
                lastPushedLocalSeq = 0L,
                lastSyncAtMs = null,
                lastSyncStatus = "paired",
                lastSyncError = null,
                pairedAtMs = nowMs,
            )

            database.withTransaction {
                syncPeerDao.deleteAll()
                syncPeerDao.upsert(entity)
            }
            workScheduler.schedulePeriodicSync()
            Log.i(TAG, "PAIR_OK server=${entity.serverDeviceName} (${entity.serverDeviceId}) endpoint=$endpoint")
            entity.toDomain()
        } finally {
            runtimeState.update { it.copy(isSyncing = false) }
        }
    }.onSuccess {
        // Immediately run an initial full sync after pairing succeeds.
        syncNow(reason = "initial_pair", forceFull = true)
    }

    /**
     * Executes `spec/protocol.md` §5.5 standard sync cycle:
     * `pull -> local LWW merge -> push (if needed) -> digest verify -> full-sync fallback`.
     */
    suspend fun syncNow(
        reason: String,
        forceFull: Boolean = false,
    ): SyncResult = syncMutex.withLock {
        val peerEntity = syncPeerDao.getPrimaryPeer() ?: return SyncResult.NotPaired
        val peer = peerEntity.toDomain()
        runtimeState.update { it.copy(isSyncing = true) }

        try {
            val sharedSecret = secretStorage.decryptSecret(peerEntity.encryptedSecret)
            val myDeviceId = preferencesRepository.getOrCreateDeviceId()

            val (_, initialDigest) = todoRepository.computeLocalDigest()
            val initialPullReq = SyncPullRequest(
                sinceSeq = if (forceFull) 0L else peer.lastPulledServerSeq,
                clientDigest = initialDigest,
                full = forceFull,
            )

            val (workingHost, workingPort, pullResp) = resolveAndPull(
                peer = peer,
                myDeviceId = myDeviceId,
                sharedSecret = sharedSecret,
                pullRequest = initialPullReq,
            )
            val workingEndpoint = EndpointResolver.formatEndpoint(workingHost, workingPort)

            // Step 2: Merge remote changes atomically.
            val mergeOutcome = todoRepository.mergeRemoteChanges(pullResp.changes)
            var latestPulledServerSeq = pullResp.serverSeq
            var latestPushedLocalSeq = peer.lastPushedLocalSeq
            var latestServerDigest = pullResp.serverDigest
            var latestLocalDigest = mergeOutcome.localDigest
            var totalPulledApplied = mergeOutcome.appliedCount
            var totalPushedApplied = 0

            // Step 3 & 4: Push local changes if digests differ or unpushed changes remain.
            if (latestLocalDigest == latestServerDigest) {
                latestPushedLocalSeq = mergeOutcome.currentLocalSeq
            } else {
                val export = todoRepository.exportChangesSince(
                    sinceSeq = latestPushedLocalSeq,
                    full = false,
                )
                if (!export.changeset.isEmpty) {
                    val pushResp = syncApiClient.push(
                        host = workingHost,
                        port = workingPort,
                        deviceId = myDeviceId,
                        sharedSecret = sharedSecret,
                        request = SyncPushRequest(
                            clientSeq = export.localSeq,
                            clientDigest = export.digest,
                            changes = export.changeset,
                        ),
                    )
                    totalPushedApplied += pushResp.appliedCount
                    latestPushedLocalSeq = export.localSeq
                    if (pushResp.prePushServerSeq == latestPulledServerSeq) {
                        latestPulledServerSeq = pushResp.serverSeq
                    }
                    latestServerDigest = pushResp.serverDigest
                    val (_, postPushDigest) = todoRepository.computeLocalDigest()
                    latestLocalDigest = postPushDigest
                }
            }

            // Step 5: Digest verification & full-sync fallback.
            if (latestLocalDigest != latestServerDigest) {
                Log.w(
                    TAG,
                    "SYNC_DIGEST_MISMATCH_FALLBACK reason=$reason local=${latestLocalDigest.take(12)} server=${latestServerDigest.take(12)}",
                )
                val fullPullResp = syncApiClient.pull(
                    host = workingHost,
                    port = workingPort,
                    deviceId = myDeviceId,
                    sharedSecret = sharedSecret,
                    request = SyncPullRequest(
                        sinceSeq = 0L,
                        clientDigest = latestLocalDigest,
                        full = true,
                    ),
                )
                val fullMerge = todoRepository.mergeRemoteChanges(fullPullResp.changes)
                totalPulledApplied += fullMerge.appliedCount
                latestPulledServerSeq = fullPullResp.serverSeq
                latestServerDigest = fullPullResp.serverDigest
                latestLocalDigest = fullMerge.localDigest

                if (latestLocalDigest != latestServerDigest) {
                    val fullExport = todoRepository.exportChangesSince(
                        sinceSeq = 0L,
                        full = true,
                    )
                    val fullPushResp = syncApiClient.push(
                        host = workingHost,
                        port = workingPort,
                        deviceId = myDeviceId,
                        sharedSecret = sharedSecret,
                        request = SyncPushRequest(
                            clientSeq = fullExport.localSeq,
                            clientDigest = fullExport.digest,
                            changes = fullExport.changeset,
                        ),
                    )
                    totalPushedApplied += fullPushResp.appliedCount
                    latestPushedLocalSeq = fullExport.localSeq
                    if (fullPushResp.prePushServerSeq == latestPulledServerSeq) {
                        latestPulledServerSeq = fullPushResp.serverSeq
                    }
                    latestServerDigest = fullPushResp.serverDigest
                    val (_, finalDigest) = todoRepository.computeLocalDigest()
                    latestLocalDigest = finalDigest
                } else {
                    latestPushedLocalSeq = fullMerge.currentLocalSeq
                }
            }

            val digestMatched = latestLocalDigest == latestServerDigest
            val summary = buildSyncSummary(totalPulledApplied, totalPushedApplied, digestMatched)
            val nowMs = System.currentTimeMillis()

            syncPeerDao.updateSyncSuccess(
                serverDeviceId = peer.serverDeviceId,
                endpoint = workingEndpoint,
                lastPulledServerSeq = latestPulledServerSeq,
                lastPushedLocalSeq = latestPushedLocalSeq,
                lastSyncAtMs = nowMs,
                status = if (digestMatched) "ok" else "digest_mismatch",
                error = if (digestMatched) null else "同步后摘要仍存在差异，将在下次重试",
            )
            runtimeState.update { it.copy(lastSyncSummary = summary) }

            Log.i(
                TAG,
                "SYNC_OK reason=$reason endpoint=$workingEndpoint pulled=$totalPulledApplied " +
                    "pushed=$totalPushedApplied matched=$digestMatched digest=${latestLocalDigest.take(12)}",
            )

            SyncResult.Success(
                pulledApplied = totalPulledApplied,
                pushedApplied = totalPushedApplied,
                digestMatched = digestMatched,
                localDigest = latestLocalDigest,
                endpoint = workingEndpoint,
                summary = summary,
            )
        } catch (t: Throwable) {
            val friendly = formatFriendlyError(t)
            Log.w(TAG, "SYNC_ERROR reason=$reason err=${t.message}")
            runCatching {
                syncPeerDao.updateSyncError(
                    serverDeviceId = peer.serverDeviceId,
                    status = "error",
                    error = friendly,
                )
            }
            SyncResult.Failure(message = friendly, cause = t)
        } finally {
            runtimeState.update { it.copy(isSyncing = false) }
        }
    }

    /**
     * Strict 1.5s pre-fire quick check per `spec/protocol.md` §5.6.
     * Returns `true` if remote changes were merged locally, `false` otherwise.
     * NEVER throws and NEVER blocks beyond [timeoutMs].
     */
    suspend fun quickCheckBeforeFire(timeoutMs: Long = PRE_FIRE_TIMEOUT_MS): Boolean =
        runCatching {
            withTimeoutOrNull(timeoutMs) {
                syncMutex.withLock {
                    val peerEntity = syncPeerDao.getPrimaryPeer() ?: return@withLock false
                    val peer = peerEntity.toDomain()
                    val endpoint = endpointResolver.resolveFastEndpoints(peer).firstOrNull()
                        ?: return@withLock false
                    val (host, port) = endpoint
                    val sharedSecret = secretStorage.decryptSecret(peerEntity.encryptedSecret)
                    val myDeviceId = preferencesRepository.getOrCreateDeviceId()
                    val (_, localDigest) = todoRepository.computeLocalDigest()

                    val httpTimeoutMs = (timeoutMs - 150L).coerceAtLeast(300L)
                    val pullResp = syncApiClient.pull(
                        host = host,
                        port = port,
                        deviceId = myDeviceId,
                        sharedSecret = sharedSecret,
                        request = SyncPullRequest(
                            sinceSeq = peer.lastPulledServerSeq,
                            clientDigest = localDigest,
                            full = false,
                        ),
                        callTimeoutMs = httpTimeoutMs,
                    )

                    if (pullResp.changes.isEmpty) {
                        return@withLock false
                    }

                    val mergeOutcome = todoRepository.mergeRemoteChanges(pullResp.changes)
                    val nextPushedSeq = if (mergeOutcome.localDigest == pullResp.serverDigest) {
                        mergeOutcome.currentLocalSeq
                    } else {
                        peer.lastPushedLocalSeq
                    }
                    syncPeerDao.updateSyncSuccess(
                        serverDeviceId = peer.serverDeviceId,
                        endpoint = EndpointResolver.formatEndpoint(host, port),
                        lastPulledServerSeq = pullResp.serverSeq,
                        lastPushedLocalSeq = nextPushedSeq,
                        lastSyncAtMs = System.currentTimeMillis(),
                        status = "ok",
                        error = null,
                    )
                    Log.i(
                        TAG,
                        "QUICK_CHECK_MERGED applied=${mergeOutcome.appliedCount} cancelled=${mergeOutcome.cancelledOccurrenceIds.size}",
                    )
                    mergeOutcome.appliedCount > 0
                }
            } ?: false
        }.getOrElse { err ->
            Log.d(TAG, "QUICK_CHECK_IGNORED err=${err.message}")
            false
        }

    suspend fun setManualEndpoint(rawEndpoint: String?): Result<String?> = runCatching {
        val peer = syncPeerDao.getPrimaryPeer()
            ?: throw IllegalStateException("尚未配对电脑")
        val trimmed = rawEndpoint?.trim().orEmpty()
        val normalized = if (trimmed.isEmpty()) {
            null
        } else {
            val (host, port) = PingProtocol.parseHostPort(trimmed)
                ?: throw IllegalArgumentException("无效地址格式，请输入如 100.64.0.10:52817 或 192.168.1.5")
            EndpointResolver.formatEndpoint(host, port)
        }
        syncPeerDao.updateManualEndpoint(peer.serverDeviceId, normalized)
        normalized
    }

    suspend fun unpair() = syncMutex.withLock {
        syncPeerDao.deleteAll()
        workScheduler.cancelPeriodicSync()
        runtimeState.value = SyncRuntimeState()
        Log.i(TAG, "UNPAIRED")
    }

    private suspend fun resolveAndPull(
        peer: SyncPeer,
        myDeviceId: String,
        sharedSecret: ByteArray,
        pullRequest: SyncPullRequest,
    ): Triple<String, Int, SyncPullResponse> {
        val tried = LinkedHashSet<Pair<String, Int>>()
        var lastIoError: Throwable? = null

        val fastEndpoints = endpointResolver.resolveFastEndpoints(peer)
        for (ep in fastEndpoints) {
            tried.add(ep)
            try {
                val resp = syncApiClient.pull(
                    host = ep.first,
                    port = ep.second,
                    deviceId = myDeviceId,
                    sharedSecret = sharedSecret,
                    request = pullRequest,
                )
                return Triple(ep.first, ep.second, resp)
            } catch (e: SyncClockSkewException) {
                throw e
            } catch (e: SyncAuthException) {
                throw e
            } catch (t: Throwable) {
                lastIoError = t
                Log.d(TAG, "Fast endpoint ${ep.first}:${ep.second} failed: ${t.message}")
            }
        }

        val discovered = endpointResolver.resolveDiscoveredEndpoints(peer.serverDeviceId)
        for (ep in discovered) {
            if (!tried.add(ep)) continue
            try {
                val resp = syncApiClient.pull(
                    host = ep.first,
                    port = ep.second,
                    deviceId = myDeviceId,
                    sharedSecret = sharedSecret,
                    request = pullRequest,
                )
                return Triple(ep.first, ep.second, resp)
            } catch (e: SyncClockSkewException) {
                throw e
            } catch (e: SyncAuthException) {
                throw e
            } catch (t: Throwable) {
                lastIoError = t
                Log.d(TAG, "Discovered endpoint ${ep.first}:${ep.second} failed: ${t.message}")
            }
        }

        throw lastIoError ?: IOException("No reachable endpoint found for ${peer.serverDeviceName}")
    }

    private fun buildSyncSummary(pulled: Int, pushed: Int, digestMatched: Boolean): String = when {
        !digestMatched -> "已同步（摘要待确认）"
        pulled == 0 && pushed == 0 -> "已是最新"
        pulled > 0 && pushed > 0 -> "接收 $pulled 条 · 发送 $pushed 条"
        pulled > 0 -> "接收 $pulled 条更新"
        else -> "发送 $pushed 条更新"
    }

    private fun formatFriendlyError(t: Throwable): String = when (t) {
        is SyncClockSkewException -> "设备时间与电脑偏差超过 5 分钟，请校准系统时间"
        is SyncAuthException -> "配对认证失败 (${t.errorCode})，请尝试重新配对"
        is SyncHttpException -> "同步服务返回错误 HTTP ${t.httpCode}"
        else -> "未连接到电脑（请确认电脑在线且在同一局域网或 Tailscale）"
    }

    companion object {
        private const val TAG = "TodoSync"
        const val PRE_FIRE_TIMEOUT_MS = 1_500L
    }
}
