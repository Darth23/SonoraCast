package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.AudioTrack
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
    val logs: List<DlnaLogEntry> = emptyList(),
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

    val uiState: StateFlow<SonoraCastUiState> = combine(
        coordinator.serverStatus,
        coordinator.localIp,
        coordinator.httpPort,
        coordinator.serverName,
        coordinator.deviceUuid,
        coordinator.musicLibrary,
        coordinator.isScanning,
        coordinator.activeStreams,
        coordinator.errorMessage,
        coordinator.logs,
        browseStackFlow
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val status = values[0] as ServerStatus
        val ip = values[1] as String
        val port = values[2] as Int
        val name = values[3] as String
        val uuid = values[4] as String
        val library = values[5] as MusicLibrary
        val scanning = values[6] as Boolean
        val streams = values[7] as Int
        val error = values[8] as String?
        @Suppress("UNCHECKED_CAST")
        val logs = values[9] as List<DlnaLogEntry>
        @Suppress("UNCHECKED_CAST")
        val stack = values[10] as List<Pair<String, String>>

        val currentEntry = stack.lastOrNull() ?: (MusicLibrary.ID_ROOT to "Biblioteca UPnP")
        val page = library.getChildren(currentEntry.first, 0, 250)

        SonoraCastUiState(
            serverStatus = status,
            localIp = ip,
            httpPort = port,
            serverName = name,
            deviceUuid = uuid,
            trackCount = library.tracks.size,
            artistCount = library.artistCount,
            albumCount = library.albumCount,
            genreCount = library.genreCount,
            activeStreams = streams,
            isScanning = scanning,
            errorMessage = error,
            logs = logs,
            currentBrowseContainerId = currentEntry.first,
            currentBrowseTitle = currentEntry.second,
            browseNodes = page.nodes,
            browseStack = stack
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SonoraCastUiState()
    )

    fun refreshLibraryAndNetwork() {
        coordinator.refreshNetworkAddress()
        viewModelScope.launch {
            coordinator.rescanLibrary()
        }
    }

    fun toggleServer() {
        val context = getApplication<Application>()
        when (coordinator.serverStatus.value) {
            ServerStatus.ACTIVE, ServerStatus.STARTING -> DlnaMediaService.stop(context)
            ServerStatus.INACTIVE, ServerStatus.ERROR -> DlnaMediaService.start(context)
        }
    }

    fun saveServerName(name: String) {
        viewModelScope.launch {
            coordinator.updateServerName(name)
        }
    }

    fun openContainer(container: MediaNode.Container) {
        val current = browseStackFlow.value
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
