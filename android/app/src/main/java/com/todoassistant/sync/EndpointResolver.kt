package com.todoassistant.sync

import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.SyncPeer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Resolves candidate `(host, port)` endpoints for a paired server in exact spec priority:
 * 1. Manual endpoint (e.g., Tailscale/ZeroTier IP)
 * 2. Last known reachable endpoint (fast path)
 * 3. mDNS `_todoassist._tcp` matching `serverDeviceId`
 * 4. UDP broadcast `TODOASSIST_DISCOVER 1` matching `serverDeviceId`
 */
@Singleton
class EndpointResolver @Inject constructor(
    private val lanDiscoveryManager: LanDiscoveryManager,
    private val udpDiscoveryClient: UdpDiscoveryClient,
) {
    /**
     * Returns fast-path endpoints (priority 1 & 2) without triggering any network discovery.
     */
    fun resolveFastEndpoints(peer: SyncPeer): List<Pair<String, Int>> {
        val endpoints = LinkedHashSet<Pair<String, Int>>()
        peer.manualEndpoint?.let { raw ->
            PingProtocol.parseHostPort(raw)?.let { endpoints.add(it) }
        }
        peer.lastKnownEndpoint?.let { raw ->
            PingProtocol.parseHostPort(raw)?.let { endpoints.add(it) }
        }
        return endpoints.toList()
    }

    /**
     * Runs mDNS lookup (priority 3) followed by UDP broadcast fallback (priority 4).
     */
    suspend fun resolveDiscoveredEndpoints(
        serverDeviceId: String,
        mdnsTimeoutMs: Long = DEFAULT_MDNS_TIMEOUT_MS,
        udpTimeoutMs: Long = UdpDiscoveryClient.DEFAULT_DISCOVER_TIMEOUT_MS,
    ): List<Pair<String, Int>> {
        val endpoints = LinkedHashSet<Pair<String, Int>>()

        // 3. mDNS
        val mdnsService = findViaMdns(serverDeviceId, mdnsTimeoutMs)
        if (mdnsService != null) {
            for (host in mdnsService.allHosts) {
                endpoints.add(host to mdnsService.port)
            }
            endpoints.add(mdnsService.host to mdnsService.port)
        }

        // 4. UDP broadcast fallback
        if (endpoints.isEmpty()) {
            val udpResults = udpDiscoveryClient.discoverOnce(
                expectedDeviceId = serverDeviceId,
                timeoutMs = udpTimeoutMs,
            )
            for (server in udpResults) {
                endpoints.add(server.host to server.port)
            }
        }

        return endpoints.toList()
    }

    private suspend fun findViaMdns(
        serverDeviceId: String,
        timeoutMs: Long,
    ): DiscoveredService? {
        val cached = lanDiscoveryManager.state.value.services.firstOrNull {
            it.deviceId == serverDeviceId
        }
        if (cached != null) return cached

        val wasDiscovering = lanDiscoveryManager.state.value.isDiscovering
        if (!wasDiscovering) {
            lanDiscoveryManager.startDiscovery()
        }
        return try {
            withTimeoutOrNull(timeoutMs) {
                lanDiscoveryManager.state
                    .mapNotNull { state -> state.services.firstOrNull { it.deviceId == serverDeviceId } }
                    .first()
            }
        } finally {
            if (!wasDiscovering) {
                lanDiscoveryManager.stopDiscovery()
            }
        }
    }

    companion object {
        private const val DEFAULT_MDNS_TIMEOUT_MS = 1_500L

        fun formatEndpoint(host: String, port: Int): String =
            if (host.contains(':') && !host.startsWith("[")) "[$host]:$port" else "$host:$port"
    }
}
