package com.example.dlna.ssdp

import android.os.Build
import com.example.dlna.xml.UpnpDescriptors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

class SsdpServer(
    private val deviceUuid: String,
    private val localIp: String,
    private val httpPort: Int,
    private val networkInterface: NetworkInterface?,
    private val onLog: (protocol: String, message: String) -> Unit
) {
    private var scope: CoroutineScope? = null
    private var socket: MulticastSocket? = null
    private var listenJob: Job? = null
    private var notifyJob: Job? = null

    private val multicastIp = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
    private val multicastGroup = InetSocketAddress(multicastIp, SSDP_PORT)
    private val locationUrl = "http://$localIp:$httpPort/description.xml"
    private val serverHeader = "Android/${Build.VERSION.RELEASE} UPnP/1.0 SonoraCast/1.0"

    private val advertisedTypes: List<Pair<String, String>> = listOf(
        "upnp:rootdevice" to "uuid:$deviceUuid::upnp:rootdevice",
        "uuid:$deviceUuid" to "uuid:$deviceUuid",
        UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER to "uuid:$deviceUuid::${UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER}",
        UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY to "uuid:$deviceUuid::${UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY}",
        UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER to "uuid:$deviceUuid::${UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER}"
    )

    fun start() {
        stop()
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope

        val multicastSocket = MulticastSocket(SSDP_PORT).apply {
            reuseAddress = true
            timeToLive = 4
            if (networkInterface != null) {
                runCatching { this.networkInterface = networkInterface }
                runCatching { joinGroup(multicastGroup, networkInterface) }
                    .onFailure { @Suppress("DEPRECATION") joinGroup(multicastIp) }
            } else {
                @Suppress("DEPRECATION")
                joinGroup(multicastIp)
            }
        }
        socket = multicastSocket

        onLog("SSDP", "Escuchando multicast $SSDP_MULTICAST_ADDRESS:$SSDP_PORT ($localIp)")

        listenJob = serverScope.launch {
            val buffer = ByteArray(4096)
            while (isActive) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    multicastSocket.receive(packet)
                    val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    if (raw.startsWith("M-SEARCH", ignoreCase = true)) {
                        handleMSearch(raw, packet.address, packet.port)
                    }
                } catch (_: Exception) {
                    if (!isActive) break
                }
            }
        }

        notifyJob = serverScope.launch {
            // Initial ssdp:alive burst per UPnP 1.0 recommendation
            sendAliveBurst()
            delay(1500L)
            sendAliveBurst()
            while (isActive) {
                delay(60_000L)
                sendAliveBurst()
            }
        }
    }

    fun stop() {
        val currentSocket = socket
        val currentScope = scope
        listenJob?.cancel()
        notifyJob?.cancel()
        listenJob = null
        notifyJob = null

        if (currentSocket != null && !currentSocket.isClosed) {
            runCatching { sendByeByeBurst(currentSocket) }
            runCatching {
                if (networkInterface != null) {
                    currentSocket.leaveGroup(multicastGroup, networkInterface)
                } else {
                    @Suppress("DEPRECATION")
                    currentSocket.leaveGroup(multicastIp)
                }
            }
            runCatching { currentSocket.close() }
        }
        socket = null
        currentScope?.cancel()
        scope = null
    }

    private fun handleMSearch(request: String, clientAddr: InetAddress, clientPort: Int) {
        val headers = parseHeaders(request)
        val st = headers["st"] ?: return
        val mx = headers["mx"]?.toIntOrNull()?.coerceIn(1, 3) ?: 1

        val matchingTargets = when {
            st.equals("ssdp:all", ignoreCase = true) -> advertisedTypes
            else -> advertisedTypes.filter { (nt, _) -> nt.equals(st, ignoreCase = true) }
        }

        if (matchingTargets.isEmpty()) return

        onLog("SSDP", "M-SEARCH (${clientAddr.hostAddress}:$clientPort) ST=$st")

        scope?.launch {
            val jitter = Random.nextLong(50L, (mx * 300L).coerceAtLeast(100L))
            delay(jitter)
            val activeSocket = socket ?: return@launch
            for ((searchTarget, usn) in matchingTargets) {
                val response = buildSearchResponse(searchTarget, usn)
                val data = response.toByteArray(Charsets.UTF_8)
                val outPacket = DatagramPacket(data, data.size, clientAddr, clientPort)
                runCatching { activeSocket.send(outPacket) }
            }
        }
    }

    private fun sendAliveBurst() {
        val activeSocket = socket ?: return
        for ((nt, usn) in advertisedTypes) {
            val msg = buildNotifyMessage(nt = nt, usn = usn, nts = "ssdp:alive", includeLocation = true)
            val data = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(data, data.size, multicastIp, SSDP_PORT)
            runCatching { activeSocket.send(packet) }
        }
        onLog("SSDP", "NOTIFY ssdp:alive → $locationUrl")
    }

    private fun sendByeByeBurst(activeSocket: MulticastSocket) {
        for ((nt, usn) in advertisedTypes) {
            val msg = buildNotifyMessage(nt = nt, usn = usn, nts = "ssdp:byebye", includeLocation = false)
            val data = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(data, data.size, multicastIp, SSDP_PORT)
            runCatching { activeSocket.send(packet) }
        }
        onLog("SSDP", "NOTIFY ssdp:byebye enviado")
    }

    internal fun buildSearchResponse(st: String, usn: String): String {
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("CACHE-CONTROL: max-age=$CACHE_MAX_AGE_SECONDS\r\n")
            append("DATE: ${rfc1123Date()}\r\n")
            append("EXT:\r\n")
            append("LOCATION: $locationUrl\r\n")
            append("SERVER: $serverHeader\r\n")
            append("ST: $st\r\n")
            append("USN: $usn\r\n")
            append("BOOTID.UPNP.ORG: 1\r\n")
            append("CONFIGID.UPNP.ORG: 1\r\n")
            append("\r\n")
        }
    }

    internal fun buildNotifyMessage(
        nt: String,
        usn: String,
        nts: String,
        includeLocation: Boolean
    ): String {
        return buildString {
            append("NOTIFY * HTTP/1.1\r\n")
            append("HOST: $SSDP_MULTICAST_ADDRESS:$SSDP_PORT\r\n")
            if (includeLocation) {
                append("CACHE-CONTROL: max-age=$CACHE_MAX_AGE_SECONDS\r\n")
                append("LOCATION: $locationUrl\r\n")
                append("SERVER: $serverHeader\r\n")
            }
            append("NT: $nt\r\n")
            append("NTS: $nts\r\n")
            append("USN: $usn\r\n")
            append("BOOTID.UPNP.ORG: 1\r\n")
            append("CONFIGID.UPNP.ORG: 1\r\n")
            append("\r\n")
        }
    }

    private fun parseHeaders(raw: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val lines = raw.split("\r\n", "\n")
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx > 0) {
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                map[key] = value
            }
        }
        return map
    }

    private fun rfc1123Date(): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date())
    }

    companion object {
        const val SSDP_MULTICAST_ADDRESS = "239.255.255.250"
        const val SSDP_PORT = 1900
        const val CACHE_MAX_AGE_SECONDS = 1800
    }
}
