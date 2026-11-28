package com.todoassistant.sync

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.todoassistant.domain.PingProtocol
import com.todoassistant.domain.SyncProtocolJson
import com.todoassistant.domain.UdpDiscoveryResponse
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton

data class UdpDiscoveredServer(
    val host: String,
    val port: Int,
    val response: UdpDiscoveryResponse,
)

data class OnlineAnnouncement(
    val host: String,
    val serverDeviceId: String,
    val port: Int,
)

/**
 * UDP port `52818` discovery fallback & Windows online announcement listener per `spec/protocol.md` §2.
 */
@Singleton
class UdpDiscoveryClient @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val wifiManager = context.getSystemService(WifiManager::class.java)

    suspend fun discoverOnce(
        expectedDeviceId: String? = null,
        timeoutMs: Long = DEFAULT_DISCOVER_TIMEOUT_MS,
    ): List<UdpDiscoveredServer> = withContext(Dispatchers.IO) {
        val results = LinkedHashMap<String, UdpDiscoveredServer>()
        val multicastLock = acquireTemporaryMulticastLock("todoassistant-udp-discover")
        var socket: DatagramSocket? = null

        try {
            socket = DatagramSocket().apply {
                broadcast = true
            }
            val payload = DISCOVER_MAGIC.toByteArray(Charsets.UTF_8)
            val targets = collectBroadcastAddresses()

            for (target in targets) {
                runCatching {
                    val packet = DatagramPacket(payload, payload.size, target, UDP_PORT)
                    socket.send(packet)
                }.onFailure { err ->
                    Log.d(TAG, "UDP discover send to ${target.hostAddress} failed: ${err.message}")
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(200L)
            val buf = ByteArray(2048)

            while (System.currentTimeMillis() < deadline) {
                val remaining = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(50)
                socket.soTimeout = remaining
                val responsePacket = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(responsePacket)
                } catch (_: SocketTimeoutException) {
                    break
                }

                val senderHost = responsePacket.address?.hostAddress?.takeIf {
                    it.isNotBlank() && !responsePacket.address.isLoopbackAddress
                } ?: continue
                val text = String(responsePacket.data, responsePacket.offset, responsePacket.length, Charsets.UTF_8).trim()
                if (!text.startsWith("{")) continue

                val parsed = runCatching {
                    SyncProtocolJson.json.decodeFromString<UdpDiscoveryResponse>(text)
                }.getOrNull() ?: continue

                if (parsed.app != PingProtocol.EXPECTED_APP || parsed.protocol < 1 || parsed.port !in 1..65535) {
                    continue
                }
                if (expectedDeviceId != null && parsed.deviceId != expectedDeviceId) {
                    continue
                }

                val server = UdpDiscoveredServer(
                    host = senderHost,
                    port = parsed.port,
                    response = parsed,
                )
                results["$senderHost:${parsed.port}"] = server
                Log.i(TAG, "UDP discovered ${parsed.deviceName} (${parsed.deviceId}) @ $senderHost:${parsed.port}")

                if (expectedDeviceId != null) {
                    break
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "UDP discover error: ${t.message}")
        } finally {
            runCatching { socket?.close() }
            releaseTemporaryMulticastLock(multicastLock)
        }

        results.values.toList()
    }

    /**
     * Listens on UDP `52818` for `TODOASSIST_ONLINE 1 <serverDeviceId> <port>` announcements
     * while the returned flow is actively collected (intended for app foreground only).
     */
    fun observeOnlineAnnouncements(): Flow<OnlineAnnouncement> = callbackFlow {
        val multicastLock = acquireTemporaryMulticastLock("todoassistant-udp-online")
        var socket: DatagramSocket? = null

        val listenerJob = launch(Dispatchers.IO) {
            try {
                val boundSocket = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(UDP_PORT))
                    soTimeout = 1_000
                }
                socket = boundSocket
                Log.i(TAG, "Listening for UDP online announcements on port $UDP_PORT")
                val buf = ByteArray(1024)
                while (isActive) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        boundSocket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }

                    val host = packet.address?.hostAddress?.takeIf {
                        it.isNotBlank() && !packet.address.isLoopbackAddress
                    } ?: continue
                    val msg = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    val parsed = parseOnlineAnnouncement(host, msg)
                    if (parsed != null) {
                        Log.i(
                            TAG,
                            "UDP online announcement from ${parsed.serverDeviceId} @ ${parsed.host}:${parsed.port}",
                        )
                        trySend(parsed)
                    }
                }
            } catch (t: Throwable) {
                if (isActive) {
                    Log.w(TAG, "UDP online listener stopped: ${t.message}")
                }
            } finally {
                runCatching { socket?.close() }
                releaseTemporaryMulticastLock(multicastLock)
            }
        }

        awaitClose {
            listenerJob.cancel()
            runCatching { socket?.close() }
            releaseTemporaryMulticastLock(multicastLock)
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val addresses = LinkedHashSet<InetAddress>()
        runCatching { addresses.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces != null && ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val bcast = ifaceAddr.broadcast
                    if (bcast is Inet4Address && !bcast.isLoopbackAddress) {
                        addresses.add(bcast)
                    }
                }
            }
        }
        return addresses.toList()
    }

    private fun acquireTemporaryMulticastLock(tag: String): WifiManager.MulticastLock? = runCatching {
        wifiManager?.createMulticastLock(tag)?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    private fun releaseTemporaryMulticastLock(lock: WifiManager.MulticastLock?) {
        runCatching {
            if (lock?.isHeld == true) {
                lock.release()
            }
        }
    }

    companion object {
        private const val TAG = "TodoUdpDiscovery"
        const val UDP_PORT = 52818
        const val DISCOVER_MAGIC = "TODOASSIST_DISCOVER 1"
        const val DEFAULT_DISCOVER_TIMEOUT_MS = 1_500L

        internal fun parseOnlineAnnouncement(host: String, rawMessage: String): OnlineAnnouncement? {
            val parts = rawMessage.trim().split(Regex("\\s+"))
            if (parts.size != 4) return null
            if (parts[0] != "TODOASSIST_ONLINE" || parts[1] != "1") return null
            val serverId = parts[2].takeIf { it.isNotBlank() } ?: return null
            val port = parts[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return OnlineAnnouncement(host = host, serverDeviceId = serverId, port = port)
        }
    }
}
