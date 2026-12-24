package com.example.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.model.DlnaLogEntry
import com.example.data.model.MediaNode
import com.example.data.model.ServerStatus
import com.example.data.prefs.ServerPreferencesRepository
import com.example.ui.components.ActivityLogsHeader
import com.example.ui.components.ActivityTabLabel
import com.example.ui.components.AudioPermissionCard
import com.example.ui.components.BroadcastHeroCard
import com.example.ui.components.BrowseBreadcrumbBar
import com.example.ui.components.EmptyLibraryCard
import com.example.ui.components.EmptyLogsCard
import com.example.ui.components.LogEntryRow
import com.example.ui.components.MediaNodeRow
import com.example.ui.components.ServerConfigCard
import com.example.ui.components.StudioTopHeader
import com.example.ui.components.VlcTestingGuideCard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@Composable
fun SonoraCastScreen(
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()

    val audioPermission = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    var hasAudioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, audioPermission) == PackageManager.PERMISSION_GRANTED
        )
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAudioPermission = granted
        if (granted) {
            viewModel.refreshLibraryAndNetwork()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar(
                    "Notificaciones desactivadas: el servidor iniciará sin aviso en la barra superior."
                )
            }
        }
        viewModel.startServer()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, context, audioPermission) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    audioPermission
                ) == PackageManager.PERMISSION_GRANTED
                if (granted != hasAudioPermission) {
                    hasAudioPermission = granted
                    if (granted) {
                        viewModel.refreshLibraryAndNetwork()
                    } else {
                        viewModel.clearLibraryOnPermissionRevoked()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(hasAudioPermission) {
        if (hasAudioPermission) {
            viewModel.ensureLibraryLoaded()
        }
    }

    var selectedTab by rememberSaveable { mutableStateOf(DashboardTab.LIBRARY) }
    var editingName by rememberSaveable { mutableStateOf(state.serverName) }
    var isEditingName by rememberSaveable { mutableStateOf(false) }
    var editingPort by rememberSaveable { mutableStateOf(state.httpPort.toString()) }
    var isEditingPort by rememberSaveable { mutableStateOf(false) }
    var portError by rememberSaveable { mutableStateOf<String?>(null) }

    val emptyLogsFlow = remember { MutableStateFlow<List<DlnaLogEntry>>(emptyList()) }
    val visibleLogsFlow = remember(selectedTab, viewModel.logs) {
        if (selectedTab == DashboardTab.ACTIVITY) viewModel.logs else emptyLogsFlow
    }
    val visibleLogs by visibleLogsFlow.collectAsStateWithLifecycle()

    BackHandler(enabled = selectedTab == DashboardTab.LIBRARY && state.browseStack.size > 1) {
        viewModel.navigateBrowseUp()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 720.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item(key = "header") {
                    StudioTopHeader(
                        status = state.serverStatus,
                        activeStreams = state.activeStreams
                    )
                }

                if (!hasAudioPermission) {
                    item(key = "permission_banner") {
                        AudioPermissionCard(
                            onGrantClick = { audioPermissionLauncher.launch(audioPermission) }
                        )
                    }
                }

                item(key = "hero_control") {
                    BroadcastHeroCard(
                        serverStatus = state.serverStatus,
                        localIp = state.localIp,
                        httpPort = state.httpPort,
                        errorMessage = state.errorMessage,
                        onToggleServer = {
                            val isStopped = state.serverStatus == ServerStatus.INACTIVE ||
                                state.serverStatus == ServerStatus.ERROR
                            if (isStopped) {
                                isEditingPort = false
                                portError = null
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                isStopped &&
                                ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.POST_NOTIFICATIONS
                                ) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                viewModel.toggleServer()
                            }
                        },
                        onRefreshNetwork = { viewModel.refreshLibraryAndNetwork() },
                        onCopyUrl = { url ->
                            if (state.localIp == "0.0.0.0") {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar("Sin IP local activa (0.0.0.0). Conéctate a Wi-Fi.")
                                }
                            } else {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                cm?.setPrimaryClip(ClipData.newPlainText("DLNA URL", url))
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (cm != null) "URL copiada: $url" else "Portapapeles no disponible"
                                    )
                                }
                            }
                        }
                    )
                }

                item(key = "server_config") {
                    val canEditPort = state.serverStatus == ServerStatus.INACTIVE ||
                        state.serverStatus == ServerStatus.ERROR
                    ServerConfigCard(
                        serverName = state.serverName,
                        editingName = editingName,
                        isEditing = isEditingName,
                        httpPort = state.httpPort,
                        editingPort = editingPort,
                        isEditingPort = isEditingPort,
                        portError = portError,
                        canEditPort = canEditPort,
                        trackCount = state.trackCount,
                        artistCount = state.artistCount,
                        albumCount = state.albumCount,
                        isScanning = state.isScanning,
                        onEditingNameChange = { updated ->
                            if (updated.length <= ServerPreferencesRepository.MAX_SERVER_NAME_LENGTH) {
                                editingName = updated
                            }
                        },
                        onToggleEdit = {
                            if (isEditingName) {
                                viewModel.saveServerName(editingName)
                                isEditingName = false
                            } else {
                                editingName = state.serverName
                                isEditingName = true
                            }
                        },
                        onCancelEdit = {
                            editingName = state.serverName
                            isEditingName = false
                        },
                        onEditingPortChange = { updated ->
                            if (updated.length <= 5 && updated.all { it in '0'..'9' }) {
                                editingPort = updated
                                portError = null
                            }
                        },
                        onToggleEditPort = {
                            if (isEditingPort) {
                                val parsed = editingPort.toIntOrNull()
                                if (parsed == null || parsed !in 1024..65535) {
                                    portError = "Usa un puerto entre 1024 y 65535"
                                } else {
                                    viewModel.saveHttpPort(parsed)
                                    isEditingPort = false
                                    portError = null
                                }
                            } else if (canEditPort) {
                                editingPort = state.httpPort.toString()
                                portError = null
                                isEditingPort = true
                            }
                        },
                        onCancelEditPort = {
                            editingPort = state.httpPort.toString()
                            portError = null
                            isEditingPort = false
                        },
                        onRescan = {
                            if (hasAudioPermission) {
                                viewModel.refreshLibraryAndNetwork()
                            } else {
                                audioPermissionLauncher.launch(audioPermission)
                            }
                        }
                    )
                }

                item(key = "tabs") {
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("dashboard_tabs")
                    ) {
                        SegmentedButton(
                            selected = selectedTab == DashboardTab.LIBRARY,
                            onClick = { selectedTab = DashboardTab.LIBRARY },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 3),
                            icon = {
                                Icon(
                                    imageVector = Icons.Rounded.LibraryMusic,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        ) {
                            Text("Biblioteca", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        SegmentedButton(
                            selected = selectedTab == DashboardTab.ACTIVITY,
                            onClick = { selectedTab = DashboardTab.ACTIVITY },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 3),
                            icon = {
                                Icon(
                                    imageVector = Icons.Rounded.Terminal,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        ) {
                            ActivityTabLabel(logsFlow = viewModel.logs)
                        }
                        SegmentedButton(
                            selected = selectedTab == DashboardTab.VLC_GUIDE,
                            onClick = { selectedTab = DashboardTab.VLC_GUIDE },
                            shape = SegmentedButtonDefaults.itemShape(index = 2, count = 3),
                            icon = {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        ) {
                            Text("VLC", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                when (selectedTab) {
                    DashboardTab.LIBRARY -> {
                        item(key = "browse_header") {
                            BrowseBreadcrumbBar(
                                title = state.currentBrowseTitle,
                                canGoBack = state.browseStack.size > 1,
                                itemCount = state.browseNodes.size,
                                onBack = { viewModel.navigateBrowseUp() }
                            )
                        }
                        if (state.browseNodes.isEmpty()) {
                            item(key = "empty_library") {
                                EmptyLibraryCard(hasPermission = hasAudioPermission)
                            }
                        } else {
                            items(
                                items = state.browseNodes,
                                key = { "${state.currentBrowseContainerId}_${it.id}" }
                            ) { node ->
                                MediaNodeRow(
                                    node = node,
                                    onClick = {
                                        if (node is MediaNode.Container) {
                                            viewModel.openContainer(node)
                                        }
                                    }
                                )
                            }
                        }
                    }

                    DashboardTab.ACTIVITY -> {
                        item(key = "activity_logs_header") {
                            ActivityLogsHeader(onClearLogs = viewModel::clearLogs)
                        }
                        if (visibleLogs.isEmpty()) {
                            item(key = "empty_logs") {
                                EmptyLogsCard()
                            }
                        } else {
                            items(
                                items = visibleLogs,
                                key = { "log_${it.id}" }
                            ) { entry ->
                                LogEntryRow(entry = entry)
                            }
                        }
                    }

                    DashboardTab.VLC_GUIDE -> {
                        item(key = "vlc_guide_card") {
                            VlcTestingGuideCard(
                                serverName = state.serverName,
                                localIp = state.localIp,
                                httpPort = state.httpPort
                            )
                        }
                    }
                }

                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }
    }
}
