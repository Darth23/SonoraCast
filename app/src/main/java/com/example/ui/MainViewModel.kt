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
import kotlinx.coroutines.flow.distinctUntilChanged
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
                val pruned = pruneBrowseStack(current, library)
                if (pruned != current) {
                    browseStackFlow.value = pruned
                }
            }
        }
    }

    private fun pruneBrowseStack(
        stack: List<Pair<String, String>>,
        library: MusicLibrary
    ): List<Pair<String, String>> {
        return stack.dropLastWhile { (id, _) ->
            id != MusicLibrary.ID_ROOT && !library.hasContainer(id)
        }.ifEmpty { listOf(MusicLibrary.ID_ROOT to "Biblioteca UPnP") }
    }

    private data class ServerInfoSnapshot(
        val status: ServerStatus,
        val ip: String,
        val port: Int,
        val name: String
    )

    private data class BrowseSnapshot(
        val trackCount: Int,
        val artistCount: Int,
        val albumCount: Int,
        val genreCount: Int,
        val currentBrowseContainerId: String,
        val currentBrowseTitle: String,
        val browseNodes: List<MediaNode>,
        val browseStack: List<Pair<String, String>>
    )

    private data class RuntimeMetaSnapshot(
        val scanning: Boolean,
        val streams: Int,
        val error: String?
    )

    private val serverInfoFlow = combine(
        coordinator.serverStatus,
        coordinator.localIp,
        coordinator.httpPort,
        coordinator.activeHttpPort,
        coordinator.serverName
    ) { status, ip, configuredPort, activePort, name ->
        val displayPort = if (status == ServerStatus.ACTIVE) activePort else configuredPort
        ServerInfoSnapshot(status, ip, displayPort, name)
    }

    private val browseFlow = combine(
        coordinator.musicLibrary,
        browseStackFlow
    ) { library, stack ->
        val validStack = pruneBrowseStack(stack, library)
        val currentEntry = validStack.last()
        val page = library.getChildren(currentEntry.first, 0, 0)
        BrowseSnapshot(
            trackCount = library.tracks.size,
            artistCount = library.artistCount,
            albumCount = library.albumCount,
            genreCount = library.genreCount,
            currentBrowseContainerId = currentEntry.first,
            currentBrowseTitle = currentEntry.second,
            browseNodes = page.nodes,
            browseStack = validStack
        )
    }.distinctUntilChanged()

    private val runtimeMetaFlow = combine(
        coordinator.isScanning,
        coordinator.activeStreams,
        coordinator.errorMessage
    ) { scanning, streams, error ->
        RuntimeMetaSnapshot(scanning, streams, error)
    }.distinctUntilChanged()

    val uiState: StateFlow<SonoraCastUiState> = combine(
        serverInfoFlow,
        coordinator.deviceUuid,
        browseFlow,
        runtimeMetaFlow
    ) { server, uuid, browse, meta ->
        SonoraCastUiState(
            serverStatus = server.status,
            localIp = server.ip,
            httpPort = server.port,
            serverName = server.name,
            deviceUuid = uuid,
            trackCount = browse.trackCount,
            artistCount = browse.artistCount,
            albumCount = browse.albumCount,
            genreCount = browse.genreCount,
            activeStreams = meta.streams,
            isScanning = meta.scanning,
            errorMessage = meta.error,
            currentBrowseContainerId = browse.currentBrowseContainerId,
            currentBrowseTitle = browse.currentBrowseTitle,
            browseNodes = browse.browseNodes,
            browseStack = browse.browseStack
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

    fun saveHttpPort(port: Int) {
        viewModelScope.launch {
            coordinator.updateHttpPort(port)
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
