package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.DlnaLogEntry
import com.example.data.model.MediaNode
import com.example.data.model.MusicLibrary
import com.example.data.model.ServerStatus
import com.example.service.DlnaMediaService
import com.example.service.DlnaServerCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class DashboardTab {
    LIBRARY,
    ACTIVITY,
    VLC_GUIDE
}

data class SonoraCastUiState(
    val serverStatus: ServerStatus = ServerStatus.INACTIVE,
    val localIp: String = "0.0.0.0",
    val httpPort: Int = 8200,
    val serverName: String = "SonoraCast Música",
    val deviceUuid: String = "",
    val trackCount: Int = 0,
    val artistCount: Int = 0,
    val albumCount: Int = 0,
    val genreCount: Int = 0,
    val activeStreams: Int = 0,
    val isScanning: Boolean = false,
    val errorMessage: String? = null,
    val currentBrowseContainerId: String = MusicLibrary.ID_ROOT,
    val currentBrowseTitle: String = "Biblioteca UPnP",
    val browseNodes: List<MediaNode> = emptyList(),
    val browseStack: List<Pair<String, String>> = emptyList()
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val coordinator = DlnaServerCoordinator.getInstance(application)
    private val browseStackFlow = MutableStateFlow<List<Pair<String, String>>>(
        listOf(MusicLibrary.ID_ROOT to "Biblioteca UPnP")
    )

    // Exposed separately so frequent SSDP/SOAP/HTTP log entries do not recompute/recompose the whole screen
    val logs: StateFlow<List<DlnaLogEntry>> = coordinator.logs

    init {
        viewModelScope.launch {
            coordinator.musicLibrary.collect { library ->
                val current = browseStackFlow.value
                val pruned = current.dropLastWhile { (id, _) ->
                    id != MusicLibrary.ID_ROOT && !library.hasContainer(id)
                }.ifEmpty { listOf(MusicLibrary.ID_ROOT to "Biblioteca UPnP") }
                if (pruned != current) {
                    browseStackFlow.value = pruned
                }
            }
        }
    }

    private data class ServerInfoSnapshot(
        val status: ServerStatus,
        val ip: String,
        val port: Int,
        val name: String,
        val uuid: String
    )

    private data class LibraryRuntimeSnapshot(
        val library: MusicLibrary,
        val scanning: Boolean,
        val streams: Int,
        val error: String?,
        val stack: List<Pair<String, String>>
    )

    private val serverInfoFlow = combine(
        coordinator.serverStatus,
        coordinator.localIp,
        coordinator.httpPort,
        coordinator.serverName,
        coordinator.deviceUuid
    ) { status, ip, port, name, uuid ->
        ServerInfoSnapshot(status, ip, port, name, uuid)
    }

    private val libraryRuntimeFlow = combine(
        coordinator.musicLibrary,
        coordinator.isScanning,
        coordinator.activeStreams,
        coordinator.errorMessage,
        browseStackFlow
    ) { library, scanning, streams, error, stack ->
        LibraryRuntimeSnapshot(library, scanning, streams, error, stack)
    }

    val uiState: StateFlow<SonoraCastUiState> = combine(
        serverInfoFlow,
        libraryRuntimeFlow
    ) { server, runtime ->
        val validStack = runtime.stack.dropLastWhile { (id, _) ->
            id != MusicLibrary.ID_ROOT && !runtime.library.hasContainer(id)
        }.ifEmpty { listOf(MusicLibrary.ID_ROOT to "Biblioteca UPnP") }
        val currentEntry = validStack.last()
        val page = runtime.library.getChildren(currentEntry.first, 0, 0)

        SonoraCastUiState(
            serverStatus = server.status,
            localIp = server.ip,
            httpPort = server.port,
            serverName = server.name,
            deviceUuid = server.uuid,
            trackCount = runtime.library.tracks.size,
            artistCount = runtime.library.artistCount,
            albumCount = runtime.library.albumCount,
            genreCount = runtime.library.genreCount,
            activeStreams = runtime.streams,
            isScanning = runtime.scanning,
            errorMessage = runtime.error,
            currentBrowseContainerId = currentEntry.first,
            currentBrowseTitle = currentEntry.second,
            browseNodes = page.nodes,
            browseStack = validStack
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SonoraCastUiState()
    )

    fun ensureLibraryLoaded() {
        coordinator.refreshNetworkAddress()
        viewModelScope.launch {
            coordinator.ensureLibraryLoaded()
        }
    }

    fun refreshLibraryAndNetwork() {
        coordinator.refreshNetworkAddress()
        viewModelScope.launch {
            coordinator.rescanLibrary()
        }
    }

    fun startServer() {
        val context = getApplication<Application>()
        if (coordinator.serverStatus.value == ServerStatus.INACTIVE ||
            coordinator.serverStatus.value == ServerStatus.ERROR
        ) {
            DlnaMediaService.start(context)
        }
    }

    fun toggleServer() {
        val context = getApplication<Application>()
        when (coordinator.serverStatus.value) {
            ServerStatus.ACTIVE, ServerStatus.STARTING -> DlnaMediaService.stop(context)
            ServerStatus.INACTIVE, ServerStatus.ERROR -> DlnaMediaService.start(context)
        }
    }

    fun clearLibraryOnPermissionRevoked() {
        coordinator.clearLibrary()
    }

    fun saveServerName(name: String) {
        viewModelScope.launch {
            coordinator.updateServerName(name)
        }
    }

    fun openContainer(container: MediaNode.Container) {
        val current = browseStackFlow.value
        if (current.lastOrNull()?.first == container.id) return
        browseStackFlow.value = current + (container.id to container.title)
    }

    fun navigateBrowseUp(): Boolean {
        val current = browseStackFlow.value
        if (current.size <= 1) return false
        browseStackFlow.value = current.dropLast(1)
        return true
    }

    fun clearLogs() {
        coordinator.clearLogs()
    }
}
