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
            val isUsable = runCatching {
                iface.isUp && !iface.isLoopback && !iface.isVirtual
            }.getOrDefault(false)
            if (!isUsable) continue

            val supportsMulticast = runCatching { iface.supportsMulticast() }.getOrDefault(false)
            val isPointToPoint = runCatching { iface.isPointToPoint }.getOrDefault(false)
            val addresses = runCatching { iface.inetAddresses?.toList().orEmpty() }
                .getOrDefault(emptyList())

            for (addr in addresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress ?: continue
                    val priority = when {
                        isPointToPoint -> 6
                        !supportsMulticast -> 5
                        iface.name.startsWith("wlan", ignoreCase = true) -> 0
                        iface.name.startsWith("eth", ignoreCase = true) -> 1
                        iface.name.startsWith("ap", ignoreCase = true) -> 2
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
