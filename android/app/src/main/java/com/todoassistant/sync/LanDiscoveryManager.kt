package com.todoassistant.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.todoassistant.domain.PingProtocol
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

data class DiscoveredService(
    val serviceName: String,
    val host: String,
    val allHosts: List<String>,
    val port: Int,
    val txtAttributes: Map<String, String>,
    val discoveredAtMs: Long,
) {
    val deviceId: String? get() = txtAttributes["id"]
    val protocolVersion: String? get() = txtAttributes["v"]
    val displayName: String get() = txtAttributes["name"]?.takeIf { it.isNotBlank() } ?: serviceName
}

data class LanDiscoveryState(
    val isDiscovering: Boolean = false,
    val multicastLockHeld: Boolean = false,
    val services: List<DiscoveredService> = emptyList(),
    val statusMessage: String = "未启动局域网发现",
    val lastError: String? = null,
)

@Singleton
class LanDiscoveryManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val nsdManager = context.getSystemService(NsdManager::class.java)
    private val wifiManager = context.getSystemService(WifiManager::class.java)
    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TodoNsdCallback").apply { isDaemon = true }
    }

    private val lock = Any()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val serviceInfoCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()
    private val resolvedServices = ConcurrentHashMap<String, DiscoveredService>()

    private val _state = MutableStateFlow(LanDiscoveryState())
    val state: StateFlow<LanDiscoveryState> = _state.asStateFlow()

    fun startDiscovery(): Unit = synchronized(lock) {
        if (discoveryListener != null) return

        resolvedServices.clear()
        acquireMulticastLock()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "mDNS discovery started for $serviceType")
                _state.update {
                    it.copy(
                        isDiscovering = true,
                        multicastLockHeld = multicastLock?.isHeld == true,
                        statusMessage = "正在搜索 $serviceType …",
                        lastError = null,
                    )
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                Log.i(TAG, "mDNS service found: $name (${serviceInfo.serviceType})")
                registerResolveCallback(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                Log.i(TAG, "mDNS service lost: $name")
                unregisterResolveCallback(name)
                resolvedServices.remove(name)
                publishServices()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "mDNS discovery stopped for $serviceType")
                _state.update {
                    it.copy(
                        isDiscovering = false,
                        multicastLockHeld = multicastLock?.isHeld == true,
                        statusMessage = "已停止局域网发现",
                    )
                }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "mDNS startDiscovery failed: errorCode=$errorCode")
                cleanupInternal()
                _state.update {
                    it.copy(
                        isDiscovering = false,
                        multicastLockHeld = false,
                        statusMessage = "局域网发现启动失败",
                        lastError = "NsdManager.discoverServices 失败 (errorCode=$errorCode)",
                    )
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS stopDiscovery failed: errorCode=$errorCode")
                cleanupInternal()
            }
        }

        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(
                PingProtocol.MDNS_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener,
            )
        }.onFailure { err ->
            Log.e(TAG, "discoverServices threw: ${err.message}", err)
            cleanupInternal()
            _state.update {
                it.copy(
                    isDiscovering = false,
                    multicastLockHeld = false,
                    statusMessage = "局域网发现异常",
                    lastError = err.message ?: err.javaClass.simpleName,
                )
            }
        }
    }

    fun stopDiscovery(): Unit = synchronized(lock) {
        val listener = discoveryListener
        if (listener != null) {
            runCatching { nsdManager.stopServiceDiscovery(listener) }
                .onFailure { Log.w(TAG, "stopServiceDiscovery error: ${it.message}") }
        }
        cleanupInternal()
        _state.update {
            it.copy(
                isDiscovering = false,
                multicastLockHeld = false,
                statusMessage = "已停止局域网发现",
            )
        }
    }

    private fun registerResolveCallback(serviceInfo: NsdServiceInfo) {
        val name = serviceInfo.serviceName ?: return
        if (serviceInfoCallbacks.containsKey(name)) return

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "ServiceInfoCallback registration failed for $name: code=$errorCode")
                serviceInfoCallbacks.remove(name, this)
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                val hosts = selectSortedHosts(updatedInfo.hostAddresses)
                val primaryHost = hosts.firstOrNull() ?: return
                val port = updatedInfo.port
                if (port <= 0) return

                val txt = updatedInfo.attributes.entries.associate { (k, v) ->
                    k to (v?.decodeToString() ?: "")
                }

                val service = DiscoveredService(
                    serviceName = updatedInfo.serviceName ?: name,
                    host = primaryHost,
                    allHosts = hosts,
                    port = port,
                    txtAttributes = txt,
                    discoveredAtMs = System.currentTimeMillis(),
                )
                Log.i(TAG, "mDNS resolved: ${service.displayName} @ $primaryHost:$port txt=$txt")
                resolvedServices[name] = service
                publishServices()
            }

            override fun onServiceLost() {
                Log.i(TAG, "mDNS service callback lost: $name")
                resolvedServices.remove(name)
                publishServices()
            }

            override fun onServiceInfoCallbackUnregistered() {
                serviceInfoCallbacks.remove(name, this)
            }
        }

        serviceInfoCallbacks[name] = callback
        runCatching {
            nsdManager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
        }.onFailure { err ->
            Log.e(TAG, "registerServiceInfoCallback failed for $name: ${err.message}", err)
            serviceInfoCallbacks.remove(name, callback)
        }
    }

    private fun unregisterResolveCallback(name: String) {
        val cb = serviceInfoCallbacks.remove(name) ?: return
        runCatching { nsdManager.unregisterServiceInfoCallback(cb) }
    }

    private fun publishServices() {
        val sorted = resolvedServices.values.sortedBy { it.displayName.lowercase() }
        _state.update {
            it.copy(
                services = sorted,
                statusMessage = if (it.isDiscovering) {
                    "正在搜索 ${PingProtocol.MDNS_SERVICE_TYPE} · 已发现 ${sorted.size} 台设备"
                } else {
                    it.statusMessage
                },
            )
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager.createMulticastLock("todoassistant-mdns").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld != true) {
                multicastLock?.acquire()
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to acquire MulticastLock: ${err.message}")
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to release MulticastLock: ${err.message}")
        }
    }

    private fun cleanupInternal() {
        discoveryListener = null
        val names = serviceInfoCallbacks.keys.toList()
        names.forEach(::unregisterResolveCallback)
        releaseMulticastLock()
    }

    private fun selectSortedHosts(addresses: List<InetAddress>): List<String> =
        addresses
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .sortedWith(
                compareByDescending<InetAddress> { it is Inet4Address }
                    .thenBy { it.hostAddress ?: "" },
            )
            .mapNotNull { it.hostAddress }
            .distinct()

    companion object {
        private const val TAG = "TodoLanDiscovery"
    }
}
