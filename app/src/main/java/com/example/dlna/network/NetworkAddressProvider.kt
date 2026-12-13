package com.example.dlna.network

import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalNetworkInfo(
    val ipv4Address: String,
    val networkInterface: NetworkInterface?
)

object NetworkAddressProvider {

    fun resolveLocalNetwork(): LocalNetworkInfo {
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.getOrDefault(emptyList())

        val candidates = mutableListOf<Pair<Int, LocalNetworkInfo>>()

        for (iface in interfaces) {
            val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isUp) continue

            for (addr in iface.inetAddresses.toList()) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    val priority = when {
                        iface.name.startsWith("wlan", ignoreCase = true) -> 0
                        iface.name.startsWith("eth", ignoreCase = true) -> 1
                        iface.name.startsWith("ap", ignoreCase = true) -> 2
                        iface.isPointToPoint -> 5
                        else -> 3
                    }
                    candidates.add(priority to LocalNetworkInfo(host, iface))
                }
            }
        }

        val best = candidates.minByOrNull { it.first }?.second
        return best ?: LocalNetworkInfo(ipv4Address = "0.0.0.0", networkInterface = null)
    }
}
