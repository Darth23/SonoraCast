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
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class SsdpServer(
    private val deviceUuid: String,
    private val localIp: String,
    private val httpPort: Int,
    private val networkInterface: NetworkInterface?,
    private val onLog: (protocol: String, message: String) -> Unit,
    private val bootId: Int = nextBootId()
) {
    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var socket: MulticastSocket? = null

    @Volatile
    private var listenJob: Job? = null

    @Volatile
    private var notifyJob: Job? = null

    private var multicastIp: InetAddress? = null
    private var multicastGroup: InetSocketAddress? = null

    private val locationUrl = "http://$localIp:$httpPort/description.xml"
    private val osRelease: String = Build.VERSION.RELEASE ?: "13"
    private val serverHeader = "Android/$osRelease UPnP/1.0 SonoraCast/1.0"
    private val configId = AtomicInteger(1)
    private val lifecycleLock = Any()
    private val searchThrottleLock = Any()
    private val mSearchResponsePermits = Semaphore(MAX_CONCURRENT_MSEARCH_RESPONSES)
    private val lastSearchByClient = HashMap<String, Long>()
    private val searchBurstByIp = HashMap<String, ArrayDeque<Long>>()

    private val advertisedTypes: List<Pair<String, String>> = listOf(
        "upnp:rootdevice" to "uuid:$deviceUuid::upnp:rootdevice",
        "uuid:$deviceUuid" to "uuid:$deviceUuid",
        UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER to "uuid:$deviceUuid::${UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER}",
        UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY to "uuid:$deviceUuid::${UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY}",
        UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER to "uuid:$deviceUuid::${UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER}"
    )

    fun start() {
        val mIp = InetAddress.getByName(SSDP_MULTICAST_ADDRESS)
        val mGroup = InetSocketAddress(mIp, SSDP_PORT)

        synchronized(lifecycleLock) {
            stopLocked()

            val multicastSocket = MulticastSocket(null)
            try {
                multicastSocket.reuseAddress = true
                multicastSocket.timeToLive = 4
                multicastSocket.bind(InetSocketAddress(SSDP_PORT))
                if (networkInterface != null) {
                    runCatching { multicastSocket.networkInterface = networkInterface }
                    runCatching { multicastSocket.joinGroup(mGroup, networkInterface) }
                        .onFailure { @Suppress("DEPRECATION") multicastSocket.joinGroup(mIp) }
                } else {
                    @Suppress("DEPRECATION")
                    multicastSocket.joinGroup(mIp)
                }
            } catch (e: Exception) {
                runCatching { multicastSocket.close() }
                throw e
            }

            val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            multicastIp = mIp
            multicastGroup = mGroup
            socket = multicastSocket
            scope = serverScope

            listenJob = serverScope.launch {
                val buffer = ByteArray(4096)
                while (isActive && !multicastSocket.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        multicastSocket.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (isMSearchRequest(raw)) {
                            handleMSearch(raw, packet.address, packet.port)
                        }
                    } catch (_: Exception) {
                        if (!isActive || multicastSocket.isClosed) break
                    }
                }
            }

            notifyJob = serverScope.launch {
                // Initial ssdp:alive burst per UPnP 1.0 recommendation
                sendAliveBurst()
                delay(1500L)
                sendAliveBurst()
                while (isActive) {
                    delay(ALIVE_INTERVAL_MS)
                    sendAliveBurst()
                }
            }
        }
        onLog("SSDP", "Escuchando multicast $SSDP_MULTICAST_ADDRESS:$SSDP_PORT ($localIp)")
    }

    fun stop() {
        val sentByeBye = synchronized(lifecycleLock) {
            stopLocked()
        }
        if (sentByeBye) {
            onLog("SSDP", "NOTIFY ssdp:byebye enviado")
        }
    }

    private fun stopLocked(): Boolean {
        val currentSocket = socket
        val currentScope = scope
        val mIp = multicastIp
        val mGroup = multicastGroup
        listenJob?.cancel()
        notifyJob?.cancel()
        listenJob = null
        notifyJob = null
        socket = null
        scope = null
        synchronized(searchThrottleLock) {
            lastSearchByClient.clear()
            searchBurstByIp.clear()
        }

        var sentByeBye = false
        if (currentSocket != null && !currentSocket.isClosed) {
            if (mIp != null) {
                sentByeBye = runCatching { sendByeByeBurst(currentSocket, mIp) }.isSuccess
                runCatching {
                    if (networkInterface != null && mGroup != null) {
                        currentSocket.leaveGroup(mGroup, networkInterface)
                    } else {
                        @Suppress("DEPRECATION")
                        currentSocket.leaveGroup(mIp)
                    }
                }
            }
            runCatching { currentSocket.close() }
        }
        currentScope?.cancel()
        return sentByeBye
    }

    fun reannounce(incrementConfigId: Boolean = false) {
        if (incrementConfigId) {
            configId.updateAndGet { current -> if (current >= 0x7FFFFFFF) 1 else current + 1 }
        }
        val currentScope = scope ?: return
        currentScope.launch {
            sendAliveBurst()
        }
    }

    private fun handleMSearch(request: String, clientAddr: InetAddress, clientPort: Int) {
        if (clientPort <= 0 || clientAddr.isMulticastAddress || clientAddr.isAnyLocalAddress) return
        val headers = parseHeaders(request)
        val man = headers["man"]?.trim()?.trim('"')
        if (!man.equals("ssdp:discover", ignoreCase = true)) return
        val st = headers["st"] ?: return
        val mx = headers["mx"]?.toIntOrNull()?.coerceIn(0, 3) ?: 1

        val matchingTargets = when {
            st.equals("ssdp:all", ignoreCase = true) -> advertisedTypes
            else -> advertisedTypes.filter { (nt, _) -> nt.equals(st, ignoreCase = true) }
        }

        if (matchingTargets.isEmpty()) return

        val clientIp = clientAddr.hostAddress.orEmpty()
        val now = System.currentTimeMillis()
        if (!allowMSearch(clientIp, st, now)) {
            return
        }

        val safeSt = if (st.length > 96) st.take(96) + "…" else st
        onLog("SSDP", "M-SEARCH ($clientIp:$clientPort) ST=$safeSt")

        val activeScope = scope ?: return
        if (!mSearchResponsePermits.tryAcquire()) return
        val released = AtomicBoolean(false)
        val releasePermit = {
            if (released.compareAndSet(false, true)) {
                mSearchResponsePermits.release()
            }
        }
        val responseJob = activeScope.launch {
            try {
                if (mx > 0) {
                    val maxDelayMs = (mx * 300L).coerceAtLeast(100L)
                    delay(Random.nextLong(50L, maxDelayMs))
                }
                val activeSocket = socket ?: return@launch
                if (activeSocket.isClosed) return@launch
                for ((searchTarget, usn) in matchingTargets) {
                    val response = buildSearchResponse(searchTarget, usn)
                    val data = response.toByteArray(Charsets.UTF_8)
                    val outPacket = DatagramPacket(data, data.size, clientAddr, clientPort)
                    runCatching { activeSocket.send(outPacket) }
                }
            } finally {
                releasePermit()
            }
        }
        responseJob.invokeOnCompletion { cause ->
            if (cause != null) {
                releasePermit()
            }
        }
    }

    private fun sendAliveBurst() {
        val activeSocket = socket ?: return
        val mIp = multicastIp ?: return
        if (activeSocket.isClosed) return
        var sentCount = 0
        for ((nt, usn) in advertisedTypes) {
            val msg = buildNotifyMessage(nt = nt, usn = usn, nts = "ssdp:alive", includeLocation = true)
            val data = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(data, data.size, mIp, SSDP_PORT)
            if (runCatching { activeSocket.send(packet) }.isSuccess) {
                sentCount++
            }
        }
        if (sentCount > 0) {
            onLog("SSDP", "NOTIFY ssdp:alive → $locationUrl")
        } else {
            onLog("SSDP", "No se pudo enviar NOTIFY ssdp:alive ($locationUrl)")
        }
    }

    private fun sendByeByeBurst(activeSocket: MulticastSocket, mIp: InetAddress) {
        for ((nt, usn) in advertisedTypes) {
            val msg = buildNotifyMessage(nt = nt, usn = usn, nts = "ssdp:byebye", includeLocation = false)
            val data = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(data, data.size, mIp, SSDP_PORT)
            runCatching { activeSocket.send(packet) }
        }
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
            append("BOOTID.UPNP.ORG: $bootId\r\n")
            append("CONFIGID.UPNP.ORG: ${configId.get()}\r\n")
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
            append("BOOTID.UPNP.ORG: $bootId\r\n")
            append("CONFIGID.UPNP.ORG: ${configId.get()}\r\n")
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
                val key = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = line.substring(idx + 1).trim()
                map[key] = value
            }
        }
        return map
    }

    private fun allowMSearch(clientIp: String, st: String, now: Long): Boolean = synchronized(searchThrottleLock) {
        // Per (IP, ST) debounce
        val clientKey = "$clientIp|${st.lowercase(Locale.ROOT)}"
        val prev = lastSearchByClient[clientKey]
        if (prev != null && now - prev < MSEARCH_MIN_INTERVAL_MS) {
            return@synchronized false
        }

        if (searchBurstByIp.size >= MAX_TRACKED_IPS && !searchBurstByIp.containsKey(clientIp)) {
            val cutoff = now - MSEARCH_BURST_WINDOW_MS
            searchBurstByIp.entries.removeAll { (_, q) -> q.isEmpty() || q.last() < cutoff }
            if (searchBurstByIp.size >= MAX_TRACKED_IPS) {
                return@synchronized false
            }
        }

        // Per-IP sliding-window burst cap prevents bypassing throttle by rotating ST
        val window = searchBurstByIp.getOrPut(clientIp) { ArrayDeque() }
        val burstCutoff = now - MSEARCH_BURST_WINDOW_MS
        while (window.isNotEmpty() && window.first() < burstCutoff) {
            window.removeFirst()
        }
        if (window.size >= MSEARCH_MAX_PER_WINDOW) {
            return@synchronized false
        }
        window.addLast(now)

        if (lastSearchByClient.size >= MAX_TRACKED_CLIENT_KEYS && !lastSearchByClient.containsKey(clientKey)) {
            val staleCutoff = now - 10_000L
            lastSearchByClient.entries.removeAll { it.value < staleCutoff }
            if (lastSearchByClient.size >= MAX_TRACKED_CLIENT_KEYS) {
                return@synchronized false
            }
        }
        lastSearchByClient[clientKey] = now

        if (lastSearchByClient.size > 128) {
            val staleCutoff = now - 10_000L
            lastSearchByClient.entries.removeAll { it.value < staleCutoff }
        }
        if (searchBurstByIp.size > 128) {
            searchBurstByIp.entries.removeAll { (_, q) -> q.isEmpty() || q.last() < burstCutoff }
        }
        true
    }

    private fun rfc1123Date(): String {
        val fmt = checkNotNull(RFC1123_FORMAT.get()) { "RFC1123 formatter unavailable" }
        return fmt.format(Date())
    }

    companion object {
        const val SSDP_MULTICAST_ADDRESS = "239.255.255.250"
        const val SSDP_PORT = 1900
        const val CACHE_MAX_AGE_SECONDS = 1800
        private const val ALIVE_INTERVAL_MS = 300_000L
        private const val MSEARCH_MIN_INTERVAL_MS = 350L
        private const val MSEARCH_BURST_WINDOW_MS = 1_000L
        private const val MSEARCH_MAX_PER_WINDOW = 6
        private const val MAX_TRACKED_IPS = 256
        private const val MAX_TRACKED_CLIENT_KEYS = 512
        private const val MAX_CONCURRENT_MSEARCH_RESPONSES = 16

        private val BOOT_ID_SEQUENCE = AtomicInteger(
            (System.currentTimeMillis() / 1000L).and(0x7FFFFFFF).toInt().coerceAtLeast(1)
        )

        internal fun nextBootId(): Int {
            return BOOT_ID_SEQUENCE.updateAndGet { current ->
                if (current >= 0x7FFFFFFF) 1 else current + 1
            }
        }

        internal fun isMSearchRequest(raw: String): Boolean {
            return raw.trimStart().startsWith("M-SEARCH ", ignoreCase = true)
        }

        private val RFC1123_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat {
                return SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }
            }
        }
    }
}
