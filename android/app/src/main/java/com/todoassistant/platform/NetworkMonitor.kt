package com.todoassistant.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.net.Inet4Address
import javax.inject.Inject
import javax.inject.Singleton

data class NetworkEvent(
    val timestampMs: Long,
    val type: String,
    val detail: String,
)

data class NetworkMonitorState(
    val isConnected: Boolean = false,
    val isWifi: Boolean = false,
    val isVpn: Boolean = false,
    val isValidated: Boolean = false,
    val summary: String = "正在监听网络状态…",
    val localIpv4: String? = null,
    val events: List<NetworkEvent> = emptyList(),
)

@Singleton
class NetworkMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)

    fun observeNetworkState(): Flow<NetworkMonitorState> = callbackFlow {
        val lock = Any()
        val events = ArrayDeque<NetworkEvent>()
        var lastCapabilitiesSignature: String? = null
        var lastIpSignature: String? = null
        var currentState = snapshotInitialState()

        fun pushEventLocked(type: String, detail: String) {
            events.addFirst(
                NetworkEvent(
                    timestampMs = System.currentTimeMillis(),
                    type = type,
                    detail = detail,
                ),
            )
            while (events.size > MAX_EVENTS) {
                events.removeLast()
            }
            currentState = currentState.copy(events = events.toList())
            trySend(currentState)
        }

        fun shouldHandleNetwork(network: Network, caps: NetworkCapabilities?): Boolean {
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) return true
            val active = connectivityManager.activeNetwork
            return active == null || active == network
        }

        synchronized(lock) {
            pushEventLocked("INIT", currentState.summary)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = connectivityManager.getNetworkCapabilities(network)
                if (!shouldHandleNetwork(network, caps)) return
                val props = connectivityManager.getLinkProperties(network)
                synchronized(lock) {
                    currentState = buildState(caps, props, events.toList())
                    pushEventLocked("AVAILABLE", "网络已连接: ${describeTransports(caps)}")
                }
            }

            override fun onLost(network: Network) {
                val active = connectivityManager.activeNetwork
                val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
                val props = active?.let { connectivityManager.getLinkProperties(it) }
                synchronized(lock) {
                    currentState = buildState(caps, props, events.toList())
                    lastCapabilitiesSignature = null
                    lastIpSignature = null
                    pushEventLocked("LOST", "网络已断开 (当前: ${currentState.summary})")
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                if (!shouldHandleNetwork(network, networkCapabilities)) return
                val transports = describeTransports(networkCapabilities)
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val signature = "$transports|validated=$validated"
                val props = connectivityManager.getLinkProperties(network)
                synchronized(lock) {
                    currentState = buildState(networkCapabilities, props, events.toList())
                    if (signature != lastCapabilitiesSignature) {
                        lastCapabilitiesSignature = signature
                        pushEventLocked(
                            "CAPABILITIES",
                            "$transports · ${if (validated) "已验证上网" else "未验证"}",
                        )
                    } else {
                        trySend(currentState)
                    }
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val caps = connectivityManager.getNetworkCapabilities(network)
                if (!shouldHandleNetwork(network, caps)) return
                val ipv4 = extractIpv4(linkProperties)
                val iface = linkProperties.interfaceName ?: "?"
                val signature = "$iface|$ipv4"
                synchronized(lock) {
                    currentState = buildState(caps, linkProperties, events.toList())
                    if (signature != lastIpSignature) {
                        lastIpSignature = signature
                        pushEventLocked("LINK", "接口 $iface · IPv4 ${ipv4 ?: "无"}")
                    }
                }
            }
        }

        // Remove implicit NET_CAPABILITY_NOT_VPN so Tailscale / ZeroTier VPN networks are observed.
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()

        runCatching {
            connectivityManager.registerNetworkCallback(request, callback)
        }.onFailure { err ->
            synchronized(lock) {
                pushEventLocked("ERROR", "注册 NetworkCallback 失败: ${err.message}")
            }
        }

        awaitClose {
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
    }

    private fun snapshotInitialState(): NetworkMonitorState {
        val active = connectivityManager.activeNetwork
        val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
        val props = active?.let { connectivityManager.getLinkProperties(it) }
        return buildState(caps, props, emptyList())
    }

    private fun buildState(
        caps: NetworkCapabilities?,
        props: LinkProperties?,
        events: List<NetworkEvent>,
    ): NetworkMonitorState {
        if (caps == null) {
            return NetworkMonitorState(
                isConnected = false,
                isWifi = false,
                isVpn = false,
                isValidated = false,
                summary = "无活跃网络连接",
                localIpv4 = null,
                events = events,
            )
        }
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val transports = describeTransports(caps)
        val ipv4 = extractIpv4(props)
        val summary = buildString {
            append(transports)
            if (!ipv4.isNullOrBlank()) append(" ($ipv4)")
            append(if (isValidated) " · 已连通" else " · 待验证")
        }
        return NetworkMonitorState(
            isConnected = true,
            isWifi = isWifi,
            isVpn = isVpn,
            isValidated = isValidated,
            summary = summary,
            localIpv4 = ipv4,
            events = events,
        )
    }

    private fun describeTransports(caps: NetworkCapabilities?): String {
        if (caps == null) return "未知网络"
        val labels = buildList {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add("Wi-Fi")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add("以太网")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add("移动网络")
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) add("VPN")
        }
        return if (labels.isEmpty()) "其他网络" else labels.joinToString(" + ")
    }

    private fun extractIpv4(props: LinkProperties?): String? =
        props?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress

    companion object {
        private const val MAX_EVENTS = 40
    }
}
