package com.example.service

import android.content.Context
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class DlnaServerCoordinator private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanner = MediaStoreAudioScanner(appContext)
    private val prefsRepo = ServerPreferencesRepository(appContext)
    private val lifecycleMutex = Mutex()
    private val logIdCounter = AtomicLong(1L)

    private var httpServer: DlnaHttpServer? = null
    private var ssdpServer: SsdpServer? = null
    private var systemUpdateId = 1

    private val _serverStatus = MutableStateFlow(ServerStatus.INACTIVE)
    val serverStatus: StateFlow<ServerStatus> = _serverStatus.asStateFlow()

    private val _localIp = MutableStateFlow(NetworkAddressProvider.resolveLocalNetwork().ipv4Address)
    val localIp: StateFlow<String> = _localIp.asStateFlow()

    private val _serverName = MutableStateFlow(ServerConfig.DEFAULT_SERVER_NAME)
    val serverName: StateFlow<String> = _serverName.asStateFlow()

    private val _httpPort = MutableStateFlow(ServerConfig.DEFAULT_HTTP_PORT)
    val httpPort: StateFlow<Int> = _httpPort.asStateFlow()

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

    suspend fun rescanLibrary(): MusicLibrary {
        _isScanning.value = true
        return try {
            val lib = scanner.scanMusicLibrary()
            _musicLibrary.value = lib
            systemUpdateId += 1
            appendLog("Media", "Biblioteca indexada: ${lib.tracks.size} canciones, ${lib.albumCount} álbumes")
            lib
        } finally {
            _isScanning.value = false
        }
    }

    fun refreshNetworkAddress() {
        _localIp.value = NetworkAddressProvider.resolveLocalNetwork().ipv4Address
    }

    suspend fun updateServerName(newName: String) {
        prefsRepo.updateServerName(newName)
        appendLog("Config", "Nombre actualizado a '${newName.trim().ifBlank { ServerConfig.DEFAULT_SERVER_NAME }}'")
    }

    suspend fun updateHttpPort(newPort: Int) {
        prefsRepo.updateHttpPort(newPort)
    }

    suspend fun startServer() = lifecycleMutex.withLock {
        if (_serverStatus.value == ServerStatus.ACTIVE || _serverStatus.value == ServerStatus.STARTING) {
            return@withLock
        }
        _serverStatus.value = ServerStatus.STARTING
        _errorMessage.value = null

        try {
            val config = prefsRepo.ensureAndGetConfig()
            _serverName.value = config.serverName
            _httpPort.value = config.httpPort
            _deviceUuid.value = config.deviceUuid

            if (_musicLibrary.value.tracks.isEmpty()) {
                rescanLibrary()
            }

            val netInfo = NetworkAddressProvider.resolveLocalNetwork()
            _localIp.value = netInfo.ipv4Address

            val contentDir = ContentDirectoryHandler(
                libraryProvider = { _musicLibrary.value },
                systemUpdateIdProvider = { systemUpdateId },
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

            val ssdp = SsdpServer(
                deviceUuid = config.deviceUuid,
                localIp = netInfo.ipv4Address,
                httpPort = config.httpPort,
                networkInterface = netInfo.networkInterface,
                onLog = ::appendLog
            )
            ssdp.start()
            ssdpServer = ssdp

            _serverStatus.value = ServerStatus.ACTIVE
            appendLog("UPnP", "Servidor '${config.serverName}' activo en ${netInfo.ipv4Address}:${config.httpPort}")
        } catch (e: Exception) {
            runCatching { ssdpServer?.stop() }
            runCatching { httpServer?.stop() }
            ssdpServer = null
            httpServer = null
            _serverStatus.value = ServerStatus.ERROR
            _errorMessage.value = e.message ?: "No se pudo iniciar el servidor DLNA"
            appendLog("Error", _errorMessage.value ?: "Fallo al iniciar")
        }
    }

    suspend fun stopServer() = lifecycleMutex.withLock {
        runCatching { ssdpServer?.stop() }
        runCatching { httpServer?.stop() }
        ssdpServer = null
        httpServer = null
        _activeStreams.value = 0
        _serverStatus.value = ServerStatus.INACTIVE
        appendLog("UPnP", "Servidor DLNA detenido")
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    private fun appendLog(protocol: String, message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        val entry = DlnaLogEntry(
            id = logIdCounter.getAndIncrement(),
            timestamp = time,
            protocol = protocol,
            message = message
        )
        _logs.value = (listOf(entry) + _logs.value).take(60)
    }

    companion object {
        @Volatile
        private var instance: DlnaServerCoordinator? = null

        fun getInstance(context: Context): DlnaServerCoordinator {
            return instance ?: synchronized(this) {
                instance ?: DlnaServerCoordinator(context).also { instance = it }
            }
        }
    }
}
