package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.model.ServerStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DlnaMediaService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lifecycleJob: Job? = null
    private var notificationObserverJob: Job? = null
    private var wifiLockObserverJob: Job? = null
    private var statusObserverJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var activeGeneration: Long? = null

    @Volatile
    private var isStoppingExplicitly = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopServerAndService()
            return START_NOT_STICKY
        }

        isStoppingExplicitly = false
        notificationObserverJob?.cancel()
        wifiLockObserverJob?.cancel()
        statusObserverJob?.cancel()
        val coordinator = DlnaServerCoordinator.getInstance(applicationContext)
        val initialText = if (coordinator.serverStatus.value == ServerStatus.ACTIVE) {
            formatNotificationText(
                ip = coordinator.localIp.value,
                port = coordinator.activeHttpPort.value,
                trackCount = coordinator.musicLibrary.value.tracks.size,
                streams = coordinator.activeStreams.value
            )
        } else {
            "Iniciando servidor DLNA…"
        }
        val initialTitle = coordinator.serverName.value.ifBlank { getString(R.string.notification_title) }
        startForegroundCompat(buildNotification(initialText, initialTitle))
        acquireNetworkLocks()

        lifecycleJob?.cancel()
        lifecycleJob = serviceScope.launch {
            coordinator.startServer { assignedGen ->
                if (!isStoppingExplicitly) {
                    activeGeneration = assignedGen
                }
            }
            val status = coordinator.serverStatus.value
            if (status == ServerStatus.ACTIVE) {
                observeAndRefreshNotification(coordinator)
            } else {
                releaseNetworkLocks()
                stopForegroundCompat()
                stopSelf()
            }
        }

        return START_STICKY
    }

    private fun observeAndRefreshNotification(coordinator: DlnaServerCoordinator) {
        notificationObserverJob?.cancel()
        wifiLockObserverJob?.cancel()
        statusObserverJob?.cancel()

        wifiLockObserverJob = serviceScope.launch {
            coordinator.activeStreams
                .map { it > 0 }
                .distinctUntilChanged()
                .collect { streaming ->
                    if (streaming) acquireWifiLock() else releaseWifiLock()
                }
        }

        statusObserverJob = serviceScope.launch {
            coordinator.serverStatus
                .collect { status ->
                    if (!isStoppingExplicitly && (status == ServerStatus.INACTIVE || status == ServerStatus.ERROR)) {
                        isStoppingExplicitly = true
                        activeGeneration = null
                        lifecycleJob?.cancel()
                        notificationObserverJob?.cancel()
                        wifiLockObserverJob?.cancel()
                        releaseNetworkLocks()
                        stopForegroundCompat()
                        stopSelf()
                        statusObserverJob?.cancel()
                    }
                }
        }

        val manager = getSystemService(NotificationManager::class.java) ?: return
        notificationObserverJob = serviceScope.launch {
            var lastPosted: Pair<String, String>? = null
            combine(
                coordinator.serverName,
                coordinator.localIp,
                coordinator.activeHttpPort,
                coordinator.musicLibrary,
                coordinator.activeStreams
            ) { name, ip, port, library, streams ->
                val title = name.ifBlank { getString(R.string.notification_title) }
                val text = formatNotificationText(ip, port, library.tracks.size, streams)
                title to text
            }
                .distinctUntilChanged()
                .conflate()
                .collect { payload ->
                    if (lastPosted != null) {
                        delay(NOTIFICATION_THROTTLE_MS)
                    }
                    if (coordinator.serverStatus.value == ServerStatus.ACTIVE && payload != lastPosted) {
                        lastPosted = payload
                        manager.notify(NOTIFICATION_ID, buildNotification(payload.second, payload.first))
                    }
                }
        }
    }

    private fun formatNotificationText(ip: String, port: Int, trackCount: Int, streams: Int): String {
        val base = if (ip == "0.0.0.0") {
            "Esperando Wi-Fi • Puerto $port • $trackCount canciones"
        } else {
            "http://$ip:$port • $trackCount canciones"
        }
        return when (streams) {
            0 -> base
            1 -> "$base • 1 stream"
            else -> "$base • $streams streams"
        }
    }

    private fun stopServerAndService() {
        isStoppingExplicitly = true
        activeGeneration = null
        lifecycleJob?.cancel()
        notificationObserverJob?.cancel()
        wifiLockObserverJob?.cancel()
        statusObserverJob?.cancel()
        val coordinator = DlnaServerCoordinator.getInstance(applicationContext)
        lifecycleJob = serviceScope.launch {
            withContext(NonCancellable) {
                coordinator.stopServer()
            }
            releaseNetworkLocks()
            stopForegroundCompat()
            stopSelf()
        }
    }

    override fun onDestroy() {
        val genToStop = activeGeneration
        val explicitStopInFlight = isStoppingExplicitly
        val skipStop = explicitStopInFlight || genToStop == null
        activeGeneration = null
        notificationObserverJob?.cancel()
        wifiLockObserverJob?.cancel()
        statusObserverJob?.cancel()
        if (!explicitStopInFlight) {
            lifecycleJob?.cancel()
        }
        releaseNetworkLocks()
        // Guarantee sockets are released if Android kills the service directly, without racing a new restart
        if (!skipStop) {
            val coordinator = DlnaServerCoordinator.getInstance(applicationContext)
            CoroutineScope(Dispatchers.IO).launch {
                coordinator.stopServer(expectedGeneration = genToStop)
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireNetworkLocks() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        if (multicastLock == null) {
            multicastLock = wifiManager.createMulticastLock("SonoraCast_SSDP_Lock").apply {
                setReferenceCounted(false)
            }
        }
        runCatching {
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun acquireWifiLock() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(lockMode, "SonoraCast_Wifi_Lock").apply {
                setReferenceCounted(false)
            }
        }
        runCatching {
            if (wifiLock?.isHeld == false) {
                wifiLock?.acquire()
            }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun releaseNetworkLocks() {
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        releaseWifiLock()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        contentText: String,
        titleText: String = getString(R.string.notification_title)
    ): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, DlnaMediaService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(titleText)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification_dlna)
            .setOngoing(true)
            .setContentIntent(openPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_stop_action),
                stopPendingIntent
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "sonoracast_dlna_channel"
        private const val NOTIFICATION_ID = 1042
        private const val NOTIFICATION_THROTTLE_MS = 400L
        const val ACTION_START = "com.aistudio.sonoracast.dlna.action.START_DLNA"
        const val ACTION_STOP = "com.aistudio.sonoracast.dlna.action.STOP_DLNA"

        fun start(context: Context) {
            val intent = Intent(context, DlnaMediaService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, DlnaMediaService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
                .onFailure { runCatching { context.stopService(intent) } }
        }
    }
}
