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
                    val priority = ipv4Priority(
                        ifaceName = iface.name,
                        isPointToPoint = isPointToPoint,
                        supportsMulticast = supportsMulticast,
                        isSiteLocal = addr.isSiteLocalAddress
                    )
                    candidates.add(priority to LocalNetworkInfo(host, iface))
                }
            }
        }

        val best = candidates.minByOrNull { it.first }?.second
        return best ?: LocalNetworkInfo(ipv4Address = "0.0.0.0", networkInterface = null)
    }

    internal fun ipv4Priority(
        ifaceName: String,
        isPointToPoint: Boolean,
        supportsMulticast: Boolean,
        isSiteLocal: Boolean
    ): Int {
        val ifacePriority = when {
            isPointToPoint -> 6
            !supportsMulticast -> 5
            ifaceName.startsWith("wlan", ignoreCase = true) -> 0
            ifaceName.startsWith("eth", ignoreCase = true) -> 1
            ifaceName.startsWith("ap", ignoreCase = true) -> 2
            else -> 3
        }
        return if (isSiteLocal) ifacePriority else ifacePriority + 10
    }
}
