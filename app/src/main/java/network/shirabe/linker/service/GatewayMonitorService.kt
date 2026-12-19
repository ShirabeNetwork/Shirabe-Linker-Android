package network.shirabe.linker.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import network.shirabe.linker.MainActivity
import network.shirabe.linker.R
import network.shirabe.linker.ShirabeLinkerApp
import network.shirabe.linker.core.GatewayLifecycleState
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.SelfHealStateMachine

/**
 * Foreground self-healing monitor service (ZERO `VpnService`).
 *
 * Watches Wi-Fi connectivity transitions via [ConnectivityManager.NetworkCallback] and runs
 * periodic off-main-thread TCP reachability probes against the Mac Gateway. If the device
 * leaves the target Wi-Fi or the Mac goes offline, automatically resets
 * `Settings.Global.HTTP_PROXY` to `:0` so internet access is never stranded.
 */
class GatewayMonitorService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var stateObserverJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val coordinator: GatewayCoordinator
        get() = (application as ShirabeLinkerApp).coordinator

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EMERGENCY_CLEAR -> {
                serviceScope.launch {
                    coordinator.emergencyClearSystemProxy()
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val initialNotification = buildNotification(coordinator.state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                initialNotification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, initialNotification)
        }

        coordinator.setMonitorServiceActive(true)
        registerWifiCallback()
        startHeartbeatLoop()
        observeStateForNotification()

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        coordinator.setMonitorServiceActive(false)
        unregisterWifiCallback()
        monitorJob?.cancel()
        stateObserverJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerWifiCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                serviceScope.launch { coordinator.handleWifiReconnected() }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val liveIpv4 = GatewayHealthProber.extractWifiIpv4(linkProperties)
                serviceScope.launch {
                    coordinator.handleWifiLinkPropertiesChanged(liveIpv4.ifEmpty { null })
                }
            }

            override fun onLost(network: Network) {
                serviceScope.launch { coordinator.handleWifiLostOrChanged() }
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                serviceScope.launch { coordinator.handleWifiLostOrChanged() }
            }
        }
        runCatching {
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        }
    }

    private fun unregisterWifiCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun startHeartbeatLoop() {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive) {
                val s = coordinator.state.value
                if (!s.userWantsProxyEnabled) {
                    stopSelf()
                    break
                }
                coordinator.refreshEnvironmentAndProbe()
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private fun observeStateForNotification() {
        stateObserverJob?.cancel()
        stateObserverJob = serviceScope.launch {
            coordinator.state.collect { uiState ->
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(NOTIFICATION_ID, buildNotification(uiState))
            }
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            coordinator.state.value.t(L10nKey.NOTIFICATION_CHANNEL_NAME),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(state: GatewayUiState): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val clearIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GatewayMonitorService::class.java).apply {
                action = ACTION_EMERGENCY_CLEAR
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val host = state.activeHost
        val contentText = when {
            state.gatewayLifecycleState == GatewayLifecycleState.STANDBY_PAUSED ->
                state.t(L10nKey.STATUS_GATEWAY_PAUSED)
            state.selfHealPhase == SelfHealStateMachine.Phase.AUTO_PAUSED ->
                state.t(L10nKey.STATUS_AUTO_PAUSED)
            state.privilegeStatus.isGlobalProxyActive && host != null ->
                "${state.t(L10nKey.STATUS_ACTIVE)} · ${host.sanitizedHost}:${host.httpProxyPort}"
            !state.isOnWifi ->
                state.t(L10nKey.WIFI_DISCONNECTED)
            else ->
                state.t(L10nKey.STATUS_STANDBY)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_ecg_pulse)
            .setContentTitle(state.t(L10nKey.NOTIFICATION_TITLE))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(
                0,
                state.t(L10nKey.NOTIFICATION_ACTION_CLEAR),
                clearIntent,
            )
            .build()
    }

    companion object {
        const val CHANNEL_ID = "shirabe_linker_gateway_monitor"
        const val NOTIFICATION_ID = 9443
        const val ACTION_START = "network.shirabe.linker.action.START_MONITOR"
        const val ACTION_STOP = "network.shirabe.linker.action.STOP_MONITOR"
        const val ACTION_EMERGENCY_CLEAR = "network.shirabe.linker.action.EMERGENCY_CLEAR"
        private const val HEARTBEAT_INTERVAL_MS = 12_000L
    }
}
