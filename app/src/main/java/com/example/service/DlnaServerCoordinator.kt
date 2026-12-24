package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.ContextCompat
import com.example.data.media.MediaStoreAudioScanner
import com.example.data.model.DlnaLogEntry
import com.example.data.model.MusicLibrary
import com.example.data.model.ServerStatus
import com.example.data.prefs.ServerConfig
import com.example.data.prefs.ServerPreferencesRepository
import com.example.dlna.connection.ConnectionManagerHandler
import com.example.dlna.content.ContentDirectoryHandler
import com.example.dlna.http.DlnaHttpServer
import com.example.dlna.network.NetworkAddressProvider
import com.example.dlna.ssdp.SsdpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class DlnaServerCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanner = MediaStoreAudioScanner(appContext)
    private val prefsRepo = ServerPreferencesRepository(appContext)
    private val lifecycleMutex = Mutex()
    private val scanMutex = Mutex()
    private val logIdCounter = AtomicLong(1L)
    private val systemUpdateId = AtomicInteger(1)
    private val hasScannedOnce = AtomicBoolean(false)
    private val libraryStateLock = Any()
    private var scanGeneration = 0L
    private val lifecycleGeneration = AtomicLong(0L)

    @Volatile
    private var httpServer: DlnaHttpServer? = null

    @Volatile
    private var ssdpServer: SsdpServer? = null

    @Volatile
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var apStateReceiver: BroadcastReceiver? = null

    private var activeSsdpInterfaceName: String? = null
    private var lastValidIp: String? = null
    private var activeBootId: Int = 1
    private var needsSsdpRejoin = false

    private val _serverStatus = MutableStateFlow(ServerStatus.INACTIVE)
    val serverStatus: StateFlow<ServerStatus> = _serverStatus.asStateFlow()

    private val _localIp = MutableStateFlow("0.0.0.0")
    val localIp: StateFlow<String> = _localIp.asStateFlow()

    private val _serverName = MutableStateFlow(ServerConfig.DEFAULT_SERVER_NAME)
    val serverName: StateFlow<String> = _serverName.asStateFlow()

    private val _httpPort = MutableStateFlow(ServerConfig.DEFAULT_HTTP_PORT)
    val httpPort: StateFlow<Int> = _httpPort.asStateFlow()

    private val _activeHttpPort = MutableStateFlow(ServerConfig.DEFAULT_HTTP_PORT)
    val activeHttpPort: StateFlow<Int> = _activeHttpPort.asStateFlow()

    private val _deviceUuid = MutableStateFlow("")
    val deviceUuid: StateFlow<String> = _deviceUuid.asStateFlow()

    private val _musicLibrary = MutableStateFlow(MusicLibrary(emptyList()))
    val musicLibrary: StateFlow<MusicLibrary> = _musicLibrary.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _activeStreams = MutableStateFlow(0)
    val activeStreams: StateFlow<Int> = _activeStreams.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _logs = MutableStateFlow<List<DlnaLogEntry>>(emptyList())
    val logs: StateFlow<List<DlnaLogEntry>> = _logs.asStateFlow()

    init {
        scope.launch {
            _localIp.value = NetworkAddressProvider.resolveLocalNetwork().ipv4Address
            val config = prefsRepo.ensureAndGetConfig()
            _serverName.value = config.serverName
            _httpPort.value = config.httpPort
            _deviceUuid.value = config.deviceUuid
            prefsRepo.configFlow.collect { updated ->
                _serverName.value = updated.serverName
                _httpPort.value = updated.httpPort
                if (updated.deviceUuid.isNotBlank()) {
                    _deviceUuid.value = updated.deviceUuid
                }
            }
        }
    }

    suspend fun ensureLibraryLoaded() {
        if (!hasScannedOnce.get()) {
            rescanLibrary()
        }
    }

    suspend fun rescanLibrary(): MusicLibrary = withContext(Dispatchers.IO) {
        scanMutex.withLock {
            _isScanning.value = true
            try {
                val startGen = synchronized(libraryStateLock) { scanGeneration }
                val lib = scanner.scanMusicLibraryOrNull()
                if (lib != null) {
                    val committed = synchronized(libraryStateLock) {
                        if (scanGeneration != startGen) {
                            false
                        } else {
                            _musicLibrary.value = lib
                            hasScannedOnce.set(true)
                            true
                        }
                    }
                    if (!committed) {
                        return@withContext _musicLibrary.value
                    }
                    systemUpdateId.incrementAndGet()
                    httpServer?.clearMissingArtCache()
                    _errorMessage.update { if (it == SCAN_WARNING_MESSAGE) null else it }
                    appendLog("Media", "Biblioteca indexada: ${lib.tracks.size} canciones, ${lib.albumCount} álbumes")
                    lib
                } else {
                    val stillCurrent = synchronized(libraryStateLock) { scanGeneration == startGen }
                    if (stillCurrent) {
                        _errorMessage.update { current ->
                            if (_serverStatus.value != ServerStatus.ERROR && current == null) {
                                SCAN_WARNING_MESSAGE
                            } else {
                                current
                            }
                        }
                        appendLog("Media", "No se pudo leer la biblioteca de audio (permiso o error temporal)")
                    }
                    _musicLibrary.value
                }
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun clearLibrary() {
        val didClear = synchronized(libraryStateLock) {
            scanGeneration++
            hasScannedOnce.set(false)
            if (_musicLibrary.value.tracks.isNotEmpty()) {
                _musicLibrary.value = MusicLibrary(emptyList())
                true
            } else {
                false
            }
        }
        httpServer?.clearArtCaches()
        if (didClear) {
            systemUpdateId.incrementAndGet()
            appendLog("Media", "Permiso de audio revocado; biblioteca vaciada")
        }
    }

    fun refreshNetworkAddress() {
        scope.launch {
            syncNetworkStateAndReannounce()
        }
    }

    suspend fun updateServerName(newName: String) {
        val sanitized = ServerPreferencesRepository.sanitizeServerName(newName)
        prefsRepo.updateServerName(sanitized)
        _serverName.value = sanitized
        if (_serverStatus.value == ServerStatus.ACTIVE) {
            ssdpServer?.reannounce(incrementConfigId = true)
        }
        appendLog("Config", "Nombre actualizado a '$sanitized'")
    }

    suspend fun updateHttpPort(newPort: Int) {
        prefsRepo.updateHttpPort(newPort)
    }

    fun currentGeneration(): Long = lifecycleGeneration.get()

    suspend fun startServer(onGenerationAssigned: ((Long) -> Unit)? = null): Long = withContext(Dispatchers.IO) {
        val gen = lifecycleMutex.withLock {
            if (_serverStatus.value == ServerStatus.ACTIVE || _serverStatus.value == ServerStatus.STARTING) {
                val existing = lifecycleGeneration.get()
                onGenerationAssigned?.invoke(existing)
                return@withContext existing
            }
            val next = lifecycleGeneration.incrementAndGet()
            onGenerationAssigned?.invoke(next)
            _serverStatus.value = ServerStatus.STARTING
            _errorMessage.value = null
            next
        }

        try {
            // Perform potentially slow MediaStore scan outside lifecycleMutex so Stop stays responsive
            if (!hasScannedOnce.get()) {
                rescanLibrary()
            }

            lifecycleMutex.withLock {
                if (lifecycleGeneration.get() != gen || _serverStatus.value != ServerStatus.STARTING) {
                    return@withLock gen
                }

                val config = prefsRepo.ensureAndGetConfig()
                _serverName.value = config.serverName
                _httpPort.value = config.httpPort
                _deviceUuid.value = config.deviceUuid

                val netInfo = NetworkAddressProvider.resolveLocalNetwork()
                _localIp.value = netInfo.ipv4Address
                val bootId = prefsRepo.allocateNextBootId()
                activeBootId = bootId

                val contentDir = ContentDirectoryHandler(
                    libraryProvider = { _musicLibrary.value },
                    systemUpdateIdProvider = { systemUpdateId.get() },
                    onLog = ::appendLog
                )
                val connMgr = ConnectionManagerHandler(onLog = ::appendLog)

                val http = DlnaHttpServer(
                    context = appContext,
                    port = config.httpPort,
                    deviceUuid = config.deviceUuid,
                    localIpProvider = { _localIp.value },
                    friendlyNameProvider = { _serverName.value },
                    libraryProvider = { _musicLibrary.value },
                    contentDirectoryHandler = contentDir,
                    connectionManagerHandler = connMgr,
                    onActiveStreamsChanged = { count -> _activeStreams.value = count },
                    onLog = ::appendLog
                )
                http.start()
                httpServer = http
                _activeHttpPort.value = config.httpPort

                if (netInfo.ipv4Address != "0.0.0.0") {
                    lastValidIp = netInfo.ipv4Address
                    val ssdp = SsdpServer(
                        deviceUuid = config.deviceUuid,
                        localIp = netInfo.ipv4Address,
                        httpPort = config.httpPort,
                        networkInterface = netInfo.networkInterface,
                        onLog = ::appendLog,
                        bootId = bootId
                    )
                    ssdp.start()
                    ssdpServer = ssdp
                    activeSsdpInterfaceName = netInfo.networkInterface?.name
                    needsSsdpRejoin = false
                    appendLog("UPnP", "Servidor '${config.serverName}' activo en ${netInfo.ipv4Address}:${config.httpPort}")
                } else {
                    ssdpServer = null
                    activeSsdpInterfaceName = null
                    needsSsdpRejoin = true
                    appendLog("UPnP", "Servidor HTTP activo en puerto ${config.httpPort}; esperando Wi-Fi para iniciar SSDP")
                }

                registerNetworkCallback()
                _serverStatus.value = ServerStatus.ACTIVE
                gen
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                lifecycleMutex.withLock {
                    if (lifecycleGeneration.get() == gen) {
                        cleanupAfterFailedStart()
                        _serverStatus.value = ServerStatus.INACTIVE
                    }
                }
            }
            throw ce
        } catch (e: Exception) {
            lifecycleMutex.withLock {
                if (lifecycleGeneration.get() == gen) {
                    cleanupAfterFailedStart()
                    _serverStatus.value = ServerStatus.ERROR
                    _errorMessage.value = e.message ?: "No se pudo iniciar el servidor DLNA"
                    appendLog("Error", _errorMessage.value ?: "Fallo al iniciar")
                }
            }
            gen
        }
    }

    private fun cleanupAfterFailedStart() {
        unregisterNetworkCallback()
        val prevSsdp = ssdpServer
        val prevHttp = httpServer
        ssdpServer = null
        httpServer = null
        activeSsdpInterfaceName = null
        lastValidIp = null
        needsSsdpRejoin = false
        runCatching { prevSsdp?.stop() }
        runCatching { prevHttp?.stop() }
        _activeStreams.value = 0
    }

    suspend fun stopServer(expectedGeneration: Long? = null) = withContext(Dispatchers.IO + NonCancellable) {
        lifecycleMutex.withLock {
            if (expectedGeneration != null && lifecycleGeneration.get() != expectedGeneration) {
                return@withLock
            }
            lifecycleGeneration.incrementAndGet()
            unregisterNetworkCallback()
            val prevSsdp = ssdpServer
            val prevHttp = httpServer
            ssdpServer = null
            httpServer = null
            activeSsdpInterfaceName = null
            lastValidIp = null
            needsSsdpRejoin = false
            runCatching { prevSsdp?.stop() }
            runCatching { prevHttp?.stop() }
            _activeStreams.value = 0
            val wasActive = _serverStatus.value != ServerStatus.INACTIVE
            _serverStatus.value = ServerStatus.INACTIVE
            if (wasActive) {
                appendLog("UPnP", "Servidor DLNA detenido")
            }
        }
    }

    private suspend fun syncNetworkStateAndReannounce(forceRejoin: Boolean = false) {
        lifecycleMutex.withLock {
            syncNetworkStateLocked(forceRejoin = forceRejoin)
        }
    }

    private fun syncNetworkStateLocked(forceRejoin: Boolean = false) {
        val netInfo = NetworkAddressProvider.resolveLocalNetwork()
        val previousIp = lastValidIp ?: _localIp.value
        val currentInterfaceName = netInfo.networkInterface?.name
        _localIp.value = netInfo.ipv4Address

        if (_serverStatus.value != ServerStatus.ACTIVE) {
            if (netInfo.ipv4Address != "0.0.0.0") {
                lastValidIp = netInfo.ipv4Address
            }
            return
        }
        if (netInfo.ipv4Address == "0.0.0.0") return

        val ipChanged = netInfo.ipv4Address != previousIp
        val interfaceChanged = currentInterfaceName != activeSsdpInterfaceName
        val ssdpMissing = ssdpServer == null
        if (!forceRejoin && !needsSsdpRejoin && !ipChanged && !interfaceChanged && !ssdpMissing) {
            lastValidIp = netInfo.ipv4Address
            return
        }

        val uuid = _deviceUuid.value
        val port = _activeHttpPort.value
        if (uuid.isBlank()) return

        val prevSsdp = ssdpServer
        ssdpServer = null
        runCatching { prevSsdp?.stop() }
        val newSsdp = SsdpServer(
            deviceUuid = uuid,
            localIp = netInfo.ipv4Address,
            httpPort = port,
            networkInterface = netInfo.networkInterface,
            onLog = ::appendLog,
            bootId = activeBootId
        )
        runCatching {
            newSsdp.start()
            ssdpServer = newSsdp
            activeSsdpInterfaceName = currentInterfaceName
            lastValidIp = netInfo.ipv4Address
            needsSsdpRejoin = false
            if (ipChanged && previousIp != "0.0.0.0") {
                appendLog("Red", "Cambio de IP detectado: $previousIp → ${netInfo.ipv4Address}, SSDP actualizado")
            } else {
                appendLog("Red", "Red actualizada (${netInfo.ipv4Address}), SSDP reanunciado")
            }
        }.onFailure { err ->
            ssdpServer = null
            activeSsdpInterfaceName = null
            needsSsdpRejoin = true
            appendLog("Error", "No se pudo reiniciar SSDP tras cambio de red: ${err.message}")
        }
    }

    private fun registerNetworkCallback() {
        unregisterNetworkCallback()
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch { syncNetworkStateAndReannounce() }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    scope.launch { syncNetworkStateAndReannounce() }
                }

                override fun onLost(network: Network) {
                    scope.launch {
                        lifecycleMutex.withLock {
                            if (_serverStatus.value != ServerStatus.ACTIVE) return@withLock
                            val netInfo = NetworkAddressProvider.resolveLocalNetwork()
                            _localIp.value = netInfo.ipv4Address
                            val currentInterfaceName = netInfo.networkInterface?.name
                            if (netInfo.ipv4Address == "0.0.0.0") {
                                needsSsdpRejoin = true
                                val staleSsdp = ssdpServer
                                ssdpServer = null
                                activeSsdpInterfaceName = null
                                if (staleSsdp != null) {
                                    runCatching { staleSsdp.stop() }
                                    appendLog("Red", "Interfaz perdida; SSDP detenido hasta recuperar conexión")
                                }
                            } else if (activeSsdpInterfaceName == null ||
                                currentInterfaceName != activeSsdpInterfaceName ||
                                ssdpServer == null
                            ) {
                                // Fail over immediately to the surviving IPv4 interface (e.g. Ethernet -> Wi-Fi)
                                syncNetworkStateLocked(forceRejoin = true)
                            }
                        }
                    }
                }
            }
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .build()
            runCatching {
                cm.registerNetworkCallback(request, callback)
                networkCallback = callback
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                scope.launch { syncNetworkStateAndReannounce() }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(ACTION_WIFI_AP_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            apStateReceiver = receiver
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback
        networkCallback = null
        if (cb != null) {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                runCatching { cm.unregisterNetworkCallback(cb) }
            }
        }
        val receiver = apStateReceiver
        apStateReceiver = null
        if (receiver != null) {
            runCatching { appContext.unregisterReceiver(receiver) }
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    private fun appendLog(protocol: String, message: String) {
        val time = checkNotNull(LOG_TIME_FORMAT.get()) { "Log time formatter unavailable" }.format(Date())
        val safeMessage = sanitizeLogText(message, MAX_LOG_MESSAGE_LENGTH)
        val safeProtocol = sanitizeLogText(protocol, MAX_LOG_PROTOCOL_LENGTH)
        val entry = DlnaLogEntry(
            id = logIdCounter.getAndIncrement(),
            timestamp = time,
            protocol = safeProtocol,
            message = safeMessage
        )
        _logs.update { current ->
            val next = ArrayList<DlnaLogEntry>(minOf(current.size + 1, MAX_LOGS))
            next.add(entry)
            val copyCount = minOf(current.size, MAX_LOGS - 1)
            for (i in 0 until copyCount) {
                next.add(current[i])
            }
            next
        }
    }

    private fun sanitizeLogText(raw: String, maxLength: Int): String {
        val sb = StringBuilder(minOf(raw.length, maxLength))
        for (ch in raw) {
            if (sb.length >= maxLength) {
                sb.append('…')
                break
            }
            if (ch >= ' ' && ch != '\u007F') {
                sb.append(ch)
            } else {
                sb.append(' ')
            }
        }
        return sb.toString().trim()
    }

    companion object {
        private const val MAX_LOGS = 60
        private const val MAX_LOG_MESSAGE_LENGTH = 240
        private const val MAX_LOG_PROTOCOL_LENGTH = 16
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val SCAN_WARNING_MESSAGE = "No se pudo leer la biblioteca de audio. Revisa el permiso de audio y vuelve a escanear."

        private val LOG_TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat {
                return SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            }
        }

        @Volatile
        private var instance: DlnaServerCoordinator? = null

        fun getInstance(context: Context): DlnaServerCoordinator {
            return instance ?: synchronized(this) {
                instance ?: DlnaServerCoordinator(context).also { instance = it }
            }
        }
    }
}
