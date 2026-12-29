package com.headunit.diagbackup

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class NetworkCandidate(
    val interfaceName: String,
    val ipAddress: String,
    val priority: Int
)

data class NetworkDetectionResult(
    val bestIp: String?,
    val bestInterface: String?,
    val candidates: List<NetworkCandidate>
)

object NetworkUtils {

    fun detectLocalIpv4(context: Context): NetworkDetectionResult {
        val candidates = mutableListOf<NetworkCandidate>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                try {
                    if (!iface.isUp || iface.isLoopback) continue
                    val name = iface.name.orEmpty()
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val host = addr.hostAddress ?: continue
                            if (host == "127.0.0.1" || host == "0.0.0.0") continue
                            val priority = scoreInterface(name, addr)
                            candidates.add(NetworkCandidate(name, host, priority))
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }

        // Fallback to WifiManager connectionInfo if no interface candidate was found
        if (candidates.isEmpty()) {
            try {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val ipInt = wifiManager?.connectionInfo?.ipAddress ?: 0
                if (ipInt != 0) {
                    val ipStr = String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        ipInt and 0xff,
                        ipInt shr 8 and 0xff,
                        ipInt shr 16 and 0xff,
                        ipInt shr 24 and 0xff
                    )
                    if (ipStr != "127.0.0.1" && ipStr != "0.0.0.0") {
                        candidates.add(NetworkCandidate("wifi", ipStr, 0))
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val sorted = candidates
            .distinctBy { "${it.interfaceName}:${it.ipAddress}" }
            .sortedWith(compareBy<NetworkCandidate> { it.priority }.thenBy { it.interfaceName })

        val best = sorted.firstOrNull()
        return NetworkDetectionResult(
            bestIp = best?.ipAddress,
            bestInterface = best?.interfaceName,
            candidates = sorted
        )
    }

    private fun scoreInterface(name: String, addr: Inet4Address): Int {
        val lower = name.lowercase(Locale.US)
        val linkLocalPenalty = if (addr.isLinkLocalAddress) 50 else 0
        val base = when {
            lower.startsWith("wlan") ||
                lower.startsWith("ap") ||
                lower.startsWith("softap") ||
                lower.startsWith("swlan") ||
                lower.startsWith("wifi") -> 0
            lower.startsWith("p2p") ||
                lower.startsWith("rndis") ||
                lower.startsWith("usb") -> 1
            lower.startsWith("eth") -> 2
            lower.startsWith("rmnet") ||
                lower.startsWith("ccmni") ||
                lower.startsWith("tun") ||
                lower.startsWith("dummy") -> 10
            else -> 4
        }
        return base + linkLocalPenalty
    }
}
