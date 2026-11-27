package com.zerolag.audio

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object AudioConfig {
    const val SAMPLE_RATE = 48000
    const val AUDIO_PORT = 50005
    const val DISCOVERY_PORT = 50006

    // 48000 Hz * 2 channels * 2 bytes/sample = 192,000 bytes/sec = 192 bytes/ms
    // 5 ms chunk = 960 bytes + 4-byte sequence header = 964 bytes (1 single Wi-Fi UDP packet)
    const val HEADER_SIZE = 4
    const val PAYLOAD_SIZE = 960
    const val PACKET_SIZE = HEADER_SIZE + PAYLOAD_SIZE

    const val BEACON_MSG = "ZLA_RX_READY"
    const val NOTIF_CHANNEL_ID = "zerolag_audio_channel"

    // Live adjustable latency cap on Receiver (each packet = 5 ms)
    // Default = 4 packets (~20 ms max jitter queue)
    @Volatile
    var maxQueuePackets: Int = 4

    @Volatile
    var isSenderRunning: Boolean = false

    @Volatile
    var isReceiverRunning: Boolean = false

    @Volatile
    var statusText: String = "Idle"

    @Volatile
    var statsText: String = "Ready to connect"

    @Volatile
    var discoveredReceiverIp: String = ""

    @Volatile
    var onStateChanged: (() -> Unit)? = null

    fun notifyUi() {
        onStateChanged?.invoke()
    }

    fun getLocalIpAddress(): String {
        val candidates = mutableListOf<Pair<Int, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val priority = when {
                    name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 1
                    name.startsWith("wlan") -> 2
                    else -> 3
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { ip ->
                            candidates.add(priority to ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return candidates.minByOrNull { it.first }?.second ?: "Not Connected"
    }

    fun getBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val broadcast = ifaceAddr.broadcast
                    if (broadcast is Inet4Address) {
                        result.add(broadcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return result.toList()
    }
}
