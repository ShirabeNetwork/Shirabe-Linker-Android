package network.shirabe.linker.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import network.shirabe.linker.BuildConfig
import network.shirabe.linker.core.AppIconVariant
import network.shirabe.linker.core.CompanionDeviceMetadata
import network.shirabe.linker.core.CompanionGatewaySseEvent
import network.shirabe.linker.core.CompanionHeartbeatPolicy
import network.shirabe.linker.core.CompanionHeartbeatTrigger
import network.shirabe.linker.core.CompanionLocale
import network.shirabe.linker.core.CompanionQRPayload
import network.shirabe.linker.core.CompanionRateLimitPolicy
import network.shirabe.linker.core.DEFAULT_COMPANION_EVENTS_PATH
import network.shirabe.linker.core.DeviceMetadataClassifier
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.GatewayLifecycleAction
import network.shirabe.linker.core.GatewayLifecycleState
import network.shirabe.linker.core.GatewayLifecycleStateMachine
import network.shirabe.linker.core.GatewayOfflineReason
import network.shirabe.linker.core.HealthProbeSnapshot
import network.shirabe.linker.core.HomeSsidResolutionSource
import network.shirabe.linker.core.HomeWifiSsidResolver
import network.shirabe.linker.core.KirikaCrypto
import network.shirabe.linker.core.L10n
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.core.PairedCompanionIdentity
import network.shirabe.linker.core.ParsedKirikaPairingFragment
import network.shirabe.linker.core.ProxyBackendPreference
import network.shirabe.linker.core.ProxySpec
import network.shirabe.linker.core.SelfHealStateMachine
import network.shirabe.linker.core.SelfRegisterCompanionDeviceRequestDto
import network.shirabe.linker.core.SelfRegisterCompanionDeviceResponseDto
import network.shirabe.linker.core.ShirabePalette
import network.shirabe.linker.core.ShirabeThemeScheme
import network.shirabe.linker.core.WifiDiscoveryResult
import network.shirabe.linker.core.WifiShellOutputParser
import network.shirabe.linker.data.AppPreferencesStore
import network.shirabe.linker.data.PersistedAppConfig
import network.shirabe.linker.data.SecureVault
import network.shirabe.linker.net.ActiveKirikaSession
import network.shirabe.linker.net.CompanionSseStreamResult
import network.shirabe.linker.net.GatewayHealthProbeOutcome
import network.shirabe.linker.net.KirikaRpcClient
import network.shirabe.linker.net.KirikaRpcException
import network.shirabe.linker.net.PairingPollStatus
import network.shirabe.linker.proxy.ActivePrivilegeBackend
import network.shirabe.linker.proxy.AndroidSystemProxyController
import network.shirabe.linker.proxy.ProxyPrivilegeStatus
import network.shirabe.linker.proxy.SystemProxyController
import rikka.shizuku.Shizuku
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class GatewayUiState(
    val hosts: List<GatewayHostProfile> = emptyList(),
    val activeHostId: String? = null,
    val themeScheme: ShirabeThemeScheme = ShirabeThemeScheme.GRAPHITE_GOLD,
    val locale: CompanionLocale = CompanionLocale.EN,
    val selectedIcon: AppIconVariant = AppIconVariant.defaultVariant,
    val backendPreference: ProxyBackendPreference = ProxyBackendPreference.AUTO,
    val userWantsProxyEnabled: Boolean = false,
    val privilegeStatus: ProxyPrivilegeStatus = ProxyPrivilegeStatus(
        hasWriteSecureSettings = false,
        shizukuInstalled = false,
        shizukuBinderAlive = false,
        shizukuPermissionGranted = false,
        activeBackend = ActivePrivilegeBackend.NONE,
        currentGlobalHttpProxy = null,
    ),
    val isOnWifi: Boolean = false,
    val currentSsid: String? = null,
    val localIpv4: String = "",
    val selfHealPhase: SelfHealStateMachine.Phase = SelfHealStateMachine.Phase.IDLE,
    val gatewayLifecycleState: GatewayLifecycleState = GatewayLifecycleState.IDLE,
    val gatewayOfflineReason: GatewayOfflineReason? = null,
    val gatewaySseConnected: Boolean = false,
    val lastProbe: HealthProbeSnapshot? = null,
    val isBusy: Boolean = false,
    val isSyncingDevice: Boolean = false,
    val isStartingPairing: Boolean = false,
    val pendingPairingSas: String? = null,
    val pairingError: String? = null,
    val pendingPairingUrl: String? = null,
    val isDeepLinkPairingMode: Boolean = false,
    val showQrPairingDialog: Boolean = false,
    val pendingSsidPickerHostId: String? = null,
    val isScanningWifi: Boolean = false,
    val wifiDiscovery: WifiDiscoveryResult = WifiDiscoveryResult(),
    val lastError: String? = null,
    val toastMessage: String? = null,
) {
    val palette: ShirabePalette get() = themeScheme.palette

    val activeHost: GatewayHostProfile?
        get() = hosts.firstOrNull { it.id == activeHostId } ?: hosts.firstOrNull()

    val pendingSsidPickerHost: GatewayHostProfile?
        get() = pendingSsidPickerHostId?.let { id -> hosts.firstOrNull { it.id == id } }

    val isOnTargetNetwork: Boolean
        get() {
            val host = activeHost ?: return false
            return isOnWifi && host.matchesWifiSsid(currentSsid)
        }

    fun t(key: L10nKey): String = L10n.tr(key, locale)
}

/**
 * Process-wide singleton coordinator shared by the Compose UI, [GatewayMonitorService],
 * and [GatewayQuickTileService]. All network I/O, TCP probing, and privileged proxy writes
 * run strictly off the main thread.
 */
class GatewayCoordinator(
    context: Context,
    private val prefsStore: AppPreferencesStore = AppPreferencesStore(context),
    private val vault: SecureVault = SecureVault(context),
    private val proxyController: SystemProxyController = AndroidSystemProxyController(context),
    private val healthProber: GatewayHealthProber = GatewayHealthProber(context),
    private val rpcClient: KirikaRpcClient = KirikaRpcClient(),
    private val iconManager: AppIconManager = AppIconManager(context),
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconcileMutex = Mutex()
    private val syncMutex = Mutex()
    private val lifecycleMutex = Mutex()
    private val actionExecutionMutex = Mutex()
    private val selfHeal = SelfHealStateMachine()
    private val lifecycleStateMachine = GatewayLifecycleStateMachine()
    private val activeSessions = ConcurrentHashMap<String, ActiveKirikaSession>()
    private val sseUnsupportedHosts = ConcurrentHashMap.newKeySet<String>()
    private val lastReportedIpv4ByHost = ConcurrentHashMap<String, String>()
    private val lastReportedSsidByHost = ConcurrentHashMap<String, String>()
    private val lastSyncAttemptByHost = ConcurrentHashMap<String, Long>()
    private val lastSyncedReconnectGenByHost = ConcurrentHashMap<String, Long>()
    private val wifiReconnectGeneration = AtomicLong(0L)
    private val pairingRunCounter = AtomicLong(0L)
    private val standbyRateLimitedUntilMs = AtomicLong(0L)
    private val hasInspectedWifiOnce = AtomicBoolean(false)
    private val monitorServiceRunning = AtomicBoolean(false)

    /**
     * `true` while interactive pairing (or the QR / deep-link pairing dialog) is active.
     * Pauses background SSE, standby `/health` probes, and periodic heartbeat traffic so
     * stale identities never trigger `401`/`429` collisions against the gateway during pairing.
     */
    private val isPairingTrafficPaused: Boolean
        get() {
            val s = _state.value
            return s.isStartingPairing || s.pendingPairingSas != null || s.showQrPairingDialog
        }

    val isMonitorServiceActive: Boolean
        get() = monitorServiceRunning.get()

    fun setMonitorServiceActive(active: Boolean) {
        monitorServiceRunning.set(active)
    }

    private var pairingJob: Job? = null
    private var toastJob: Job? = null
    private var sseJob: Job? = null
    private var sseHostId: String? = null
    private var standbyHealthJob: Job? = null
    private var standbyHealthHostId: String? = null

    private val _state = MutableStateFlow(loadInitialState())
    val state: StateFlow<GatewayUiState> = _state.asStateFlow()

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        scope.launch { refreshPrivilegeStatus() }
    }
    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        scope.launch { refreshPrivilegeStatus() }
    }
    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SystemProxyController.SHIZUKU_PERMISSION_REQUEST_CODE) {
                scope.launch {
                    refreshPrivilegeStatus()
                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        val s = _state.value
                        if (!s.privilegeStatus.hasWriteSecureSettings) {
                            // Offer seamless self-grant on Shizuku approval
                            grantWriteSecureSettingsViaShizuku(silentSuccess = true)
                        }
                    }
                }
            }
        }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
        }
        scope.launch {
            refreshPrivilegeStatus()
            refreshEnvironmentAndProbe()
            if (_state.value.userWantsProxyEnabled && _state.value.activeHost != null) {
                startMonitorService()
            }
        }
    }

    private fun loadInitialState(): GatewayUiState {
        val persisted = prefsStore.load()
        return GatewayUiState(
            hosts = persisted.hosts,
            activeHostId = persisted.activeHostId,
            themeScheme = persisted.themeScheme,
            locale = persisted.locale,
            selectedIcon = runCatching { iconManager.currentIcon() }.getOrDefault(AppIconVariant.defaultVariant),
            backendPreference = persisted.backendPreference,
            userWantsProxyEnabled = persisted.userWantsProxyEnabled,
        )
    }

    private fun persistCurrentState() {
        val s = _state.value
        prefsStore.save(
            PersistedAppConfig(
                hosts = s.hosts,
                activeHostId = s.activeHostId,
                themeScheme = s.themeScheme,
                locale = s.locale,
                backendPreference = s.backendPreference,
                userWantsProxyEnabled = s.userWantsProxyEnabled,
            ),
        )
    }

    fun dismissError() {
        _state.update { it.copy(lastError = null) }
    }

    fun showToast(message: String) {
        _state.update { it.copy(toastMessage = message) }
        toastJob?.cancel()
        toastJob = scope.launch {
            delay(2_400L)
            _state.update { current ->
                if (current.toastMessage == message) current.copy(toastMessage = null) else current
            }
        }
    }

    suspend fun refreshPrivilegeStatus(): ProxyPrivilegeStatus {
        val status = proxyController.inspectStatus(_state.value.backendPreference)
        _state.update { it.copy(privilegeStatus = status) }
        requestTileUpdate()
        return status
    }

    fun requestShizukuPermission() {
        val requested = proxyController.requestShizukuPermission()
        if (!requested) {
            _state.update { it.copy(lastError = it.t(L10nKey.SHIZUKU_NOT_RUNNING)) }
        }
    }

    suspend fun grantWriteSecureSettingsViaShizuku(silentSuccess: Boolean = false) {
        _state.update { it.copy(isBusy = true, lastError = null) }
        try {
            val result = proxyController.grantWriteSecureSettingsViaShizuku()
            refreshPrivilegeStatus()
            if (result.success) {
                if (!silentSuccess) {
                    showToast(_state.value.t(L10nKey.PERMISSION_READY_DIRECT))
                }
            } else {
                _state.update { it.copy(lastError = result.errorMessage) }
            }
        } finally {
            _state.update { it.copy(isBusy = false) }
        }
    }

    suspend fun setProxyEnabled(enabled: Boolean) {
        val host = _state.value.activeHost
        if (enabled && host == null) {
            _state.update { it.copy(lastError = it.t(L10nKey.STATUS_NOT_CONFIGURED)) }
            return
        }
        _state.update { it.copy(isBusy = true, lastError = null) }
        try {
            if (enabled && host != null) {
                val priv = refreshPrivilegeStatus()
                if (!priv.isReady) {
                    _state.update {
                        it.copy(
                            userWantsProxyEnabled = false,
                            lastError = "Missing WRITE_SECURE_SETTINGS / Shizuku permission. Authorize Shizuku or run: ${ProxySpec.ADB_GRANT_COMMAND}",
                        )
                    }
                    persistCurrentState()
                    return
                }
                _state.update { it.copy(userWantsProxyEnabled = true) }
                persistCurrentState()
                startMonitorService()
                reconcileProxyAndProbe(forceApplyIfHealthy = true)
            } else {
                _state.update { it.copy(userWantsProxyEnabled = false) }
                selfHeal.reset()
                _state.update {
                    it.copy(
                        selfHealPhase = selfHeal.phase,
                        lastProbe = selfHeal.lastProbe,
                    )
                }
                persistCurrentState()
                val res = proxyController.clearProxy(_state.value.backendPreference)
                refreshPrivilegeStatus()
                stopMonitorService()
                if (!res.success && _state.value.privilegeStatus.isGlobalProxyActive) {
                    _state.update { it.copy(lastError = res.errorMessage) }
                } else {
                    showToast(_state.value.t(L10nKey.STATUS_DISABLED))
                }
            }
        } finally {
            _state.update { it.copy(isBusy = false) }
            requestTileUpdate()
        }
    }

    suspend fun emergencyClearSystemProxy() {
        _state.update { it.copy(isBusy = true, lastError = null, userWantsProxyEnabled = false) }
        selfHeal.reset()
        persistCurrentState()
        try {
            val res = proxyController.clearProxy(_state.value.backendPreference)
            refreshPrivilegeStatus()
            stopMonitorService()
            _state.update {
                it.copy(
                    selfHealPhase = selfHeal.phase,
                    lastProbe = selfHeal.lastProbe,
                )
            }
            if (res.success) {
                showToast(_state.value.t(L10nKey.EMERGENCY_RESET_SUCCESS))
            } else {
                _state.update { it.copy(lastError = res.errorMessage) }
            }
        } finally {
            _state.update { it.copy(isBusy = false) }
            requestTileUpdate()
        }
    }

    suspend fun handleWifiReconnected(observedIpv4: String? = null) {
        wifiReconnectGeneration.incrementAndGet()
        reconcileProxyAndProbe(
            forceApplyIfHealthy = false,
            observedIpv4Hint = observedIpv4,
        )
    }

    suspend fun handleWifiLinkPropertiesChanged(observedIpv4: String?) {
        val cleanIp = observedIpv4?.trim().orEmpty()
        val snapshot = _state.value
        val host = snapshot.activeHost
        val lastKnownIp = host?.let { h ->
            lastReportedIpv4ByHost[h.id]?.trim()?.takeIf { it.isNotEmpty() }
                ?: h.lastRegistration?.observedPeerIp?.trim()?.takeIf { it.isNotEmpty() }
        }.orEmpty()
        val hasPendingReconnect = host != null &&
            wifiReconnectGeneration.get() > (lastSyncedReconnectGenByHost[host.id] ?: 0L)
        val ipChanged = cleanIp.isEmpty() ||
            cleanIp != snapshot.localIpv4 ||
            (host?.pairedIdentity != null && cleanIp != lastKnownIp)
        if (!snapshot.isOnWifi || ipChanged || hasPendingReconnect) {
            reconcileProxyAndProbe(
                forceApplyIfHealthy = false,
                observedIpv4Hint = cleanIp.ifEmpty { null },
            )
        }
    }

    suspend fun handleAppForegroundResume() {
        refreshPrivilegeStatus()
        wifiReconnectGeneration.incrementAndGet()
        reconcileProxyAndProbe(forceApplyIfHealthy = false)
    }

    suspend fun handleWifiLostOrChanged() {
        reconcileProxyAndProbe(forceApplyIfHealthy = false)
    }

    suspend fun refreshEnvironmentAndProbe() {
        reconcileProxyAndProbe(forceApplyIfHealthy = false)
    }

    private suspend fun resolveCurrentSsid(
        wifi: WifiEnvironmentSnapshot,
        priv: ProxyPrivilegeStatus,
    ): String? = if (wifi.isOnWifi &&
        wifi.ssid == null &&
        priv.shizukuBinderAlive &&
        priv.shizukuPermissionGranted
    ) {
        proxyController.readCurrentWifiSsidViaShizuku()
    } else {
        wifi.ssid
    }

    private suspend fun reconcileProxyAndProbe(
        forceApplyIfHealthy: Boolean,
        observedIpv4Hint: String? = null,
    ) = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            if (isPairingTrafficPaused) {
                return@withLock
            }
            val previousIsOnWifi = _state.value.isOnWifi
            val wasInitialized = hasInspectedWifiOnce.getAndSet(true)
            val wifi = healthProber.inspectWifiEnvironment()
            val priv = proxyController.inspectStatus(_state.value.backendPreference)
            val resolvedSsid = resolveCurrentSsid(wifi, priv)
            val effectiveIpv4 = if (wifi.isOnWifi) {
                observedIpv4Hint?.trim()?.takeIf { it.isNotEmpty() } ?: wifi.localIpv4
            } else {
                ""
            }
            if (wasInitialized && !previousIsOnWifi && wifi.isOnWifi) {
                wifiReconnectGeneration.incrementAndGet()
            }
            _state.update {
                it.copy(
                    isOnWifi = wifi.isOnWifi,
                    currentSsid = resolvedSsid,
                    localIpv4 = effectiveIpv4,
                    privilegeStatus = priv,
                )
            }

            val currentState = _state.value
            val host = currentState.activeHost
            if (host == null || host.sanitizedHost.isEmpty()) {
                stopGatewayLifecycleLoops()
                selfHeal.reset()
                lifecycleMutex.withLock { lifecycleStateMachine.reset() }
                _state.update {
                    it.copy(
                        selfHealPhase = selfHeal.phase,
                        gatewayLifecycleState = GatewayLifecycleState.IDLE,
                        gatewayOfflineReason = null,
                        gatewaySseConnected = false,
                        lastProbe = null,
                    )
                }
                requestTileUpdate()
                return@withLock
            }

            val onTargetWifi = wifi.isOnWifi && host.matchesWifiSsid(resolvedSsid)
            if (!onTargetWifi) {
                stopGatewaySse()
                val departAction = selfHeal.recordNetworkDeparted(proxyCurrentlyApplied = priv.isGlobalProxyActive)
                if (departAction == SelfHealStateMachine.Action.PAUSE_PROXY && priv.isReady) {
                    proxyController.clearProxy(currentState.backendPreference)
                }
                val updatedPriv = proxyController.inspectStatus(currentState.backendPreference)
                _state.update {
                    it.copy(
                        privilegeStatus = updatedPriv,
                        selfHealPhase = selfHeal.phase,
                        gatewaySseConnected = false,
                        lastProbe = selfHeal.lastProbe,
                    )
                }
                requestTileUpdate()
                return@withLock
            }

            // While in Gateway Standby/Paused state, NEVER re-apply proxy from a raw TCP probe.
            // Keep HTTP_PROXY cleared (:0) and trigger a signed GET /health recovery probe instead.
            val currentLifecycle = lifecycleMutex.withLock { lifecycleStateMachine.state }
            if (currentLifecycle == GatewayLifecycleState.STANDBY_PAUSED && host.pairedIdentity != null) {
                if (priv.isGlobalProxyActive && priv.isReady) {
                    proxyController.clearProxy(currentState.backendPreference)
                }
                val updatedPriv = proxyController.inspectStatus(currentState.backendPreference)
                _state.update { it.copy(privilegeStatus = updatedPriv) }
                ensureStandbyHealthPolling(host.id)
                if (System.currentTimeMillis() >= standbyRateLimitedUntilMs.get()) {
                    scope.launch { probeStandbyHealthOnce(host.id) }
                }
                requestTileUpdate()
                return@withLock
            }

            val snapshot = healthProber.probeTcp(host.sanitizedHost, host.httpProxyPort)
            val action = selfHeal.recordProbe(
                snapshot = snapshot,
                autoHealEnabled = host.autoHealEnabled,
                failureThreshold = host.clampedFailureThreshold,
                userWantsProxyEnabled = currentState.userWantsProxyEnabled,
                isOnTargetNetwork = true,
            )

            _state.update {
                it.copy(
                    selfHealPhase = selfHeal.phase,
                    lastProbe = selfHeal.lastProbe,
                )
            }

            val specResult = ProxySpec.fromProfile(host)
            when (action) {
                SelfHealStateMachine.Action.PAUSE_PROXY -> {
                    if (priv.isReady) {
                        val res = proxyController.clearProxy(currentState.backendPreference)
                        if (!res.success) {
                            _state.update { it.copy(lastError = res.errorMessage) }
                        }
                    }
                }
                SelfHealStateMachine.Action.RESTORE_PROXY -> {
                    wifiReconnectGeneration.incrementAndGet()
                    if (priv.isReady && specResult.isSuccess) {
                        val res = proxyController.applyProxy(specResult.getOrThrow(), currentState.backendPreference)
                        if (!res.success) {
                            _state.update { it.copy(lastError = res.errorMessage) }
                        }
                    }
                }
                SelfHealStateMachine.Action.NONE -> {
                    val spec = specResult.getOrNull()
                    if (spec != null &&
                        currentState.userWantsProxyEnabled &&
                        snapshot.reachable &&
                        priv.isReady &&
                        (forceApplyIfHealthy || priv.currentGlobalHttpProxy != spec.globalHttpProxyValue)
                    ) {
                        val res = proxyController.applyProxy(spec, currentState.backendPreference)
                        if (!res.success) {
                            _state.update { it.copy(lastError = res.errorMessage) }
                        } else if (forceApplyIfHealthy) {
                            showToast(_state.value.t(L10nKey.STATUS_ACTIVE))
                        }
                    }
                }
            }

            val nowSecs = System.currentTimeMillis() / 1000L
            val currentReconnectGen = wifiReconnectGeneration.get()
            val lastSyncedGen = lastSyncedReconnectGenByHost[host.id] ?: 0L
            val heartbeatTrigger = CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = wifi.isOnWifi,
                isHostReachable = snapshot.reachable,
                hasPairedIdentity = host.pairedIdentity != null,
                currentWifiIpv4 = effectiveIpv4,
                currentSsid = resolvedSsid,
                lastReportedIpv4 = lastReportedIpv4ByHost[host.id],
                lastReportedSsid = lastReportedSsidByHost[host.id],
                lastSyncAttemptUnixSecs = lastSyncAttemptByHost[host.id],
                lastRegistration = host.lastRegistration,
                nowUnixSecs = nowSecs,
                wifiJustReconnected = currentReconnectGen > lastSyncedGen,
            )
            if (heartbeatTrigger is CompanionHeartbeatTrigger.SyncNow && !_state.value.isSyncingDevice) {
                lastSyncAttemptByHost[host.id] = nowSecs
                scope.launch {
                    syncCompanionRegistration(
                        silent = true,
                        observedWifiIpv4 = effectiveIpv4,
                        observedSsid = resolvedSsid,
                        expectedHostId = host.id,
                    )
                }
            }

            if (snapshot.reachable && host.pairedIdentity != null && currentLifecycle != GatewayLifecycleState.REVOKED) {
                ensureGatewaySseSubscribed(host.id)
            }

            val finalPriv = proxyController.inspectStatus(_state.value.backendPreference)
            _state.update { it.copy(privilegeStatus = finalPriv) }
            requestTileUpdate()
        }
    }

    // MARK: - Host CRUD & QR Import

    fun upsertHost(profile: GatewayHostProfile, bearerToken: String? = null, probeAfter: Boolean = true) {
        _state.update { current ->
            val updated = current.hosts.toMutableList()
            val idx = updated.indexOfFirst { it.id == profile.id }
            if (idx >= 0) updated[idx] = profile else updated.add(profile)
            val newActiveId = if (current.activeHostId == null || current.activeHostId == profile.id) {
                profile.id
            } else {
                current.activeHostId
            }
            current.copy(hosts = updated, activeHostId = newActiveId)
        }
        if (bearerToken != null) {
            vault.writeString("relay-token-${profile.id}", bearerToken)
        }
        persistCurrentState()
        if (probeAfter) {
            scope.launch { refreshEnvironmentAndProbe() }
        }
    }

    fun selectHost(hostId: String) {
        stopGatewayLifecycleLoops()
        selfHeal.reset()
        scope.launch { lifecycleMutex.withLock { lifecycleStateMachine.reset() } }
        _state.update {
            it.copy(
                activeHostId = hostId,
                selfHealPhase = selfHeal.phase,
                gatewayLifecycleState = GatewayLifecycleState.IDLE,
                gatewayOfflineReason = null,
                gatewaySseConnected = false,
                lastProbe = null,
            )
        }
        persistCurrentState()
        scope.launch { refreshEnvironmentAndProbe() }
    }

    fun deleteHost(hostId: String) {
        if (sseHostId == hostId || standbyHealthHostId == hostId || _state.value.activeHost?.id == hostId) {
            stopGatewayLifecycleLoops()
            scope.launch { lifecycleMutex.withLock { lifecycleStateMachine.reset() } }
        }
        val doomed = _state.value.hosts.firstOrNull { it.id == hostId }
        if (doomed != null) {
            vault.delete("relay-token-${doomed.id}")
            doomed.pairedIdentity?.vaultPrivateKeyId?.let { vault.delete(it) }
        }
        activeSessions.remove(hostId)
        sseUnsupportedHosts.remove(hostId)
        lastReportedIpv4ByHost.remove(hostId)
        lastReportedSsidByHost.remove(hostId)
        lastSyncAttemptByHost.remove(hostId)
        lastSyncedReconnectGenByHost.remove(hostId)
        _state.update { current ->
            val remaining = current.hosts.filterNot { it.id == hostId }
            val nextActive = if (current.activeHostId == hostId) remaining.firstOrNull()?.id else current.activeHostId
            current.copy(
                hosts = remaining,
                activeHostId = nextActive,
                gatewayLifecycleState = if (current.activeHostId == hostId) GatewayLifecycleState.IDLE else current.gatewayLifecycleState,
                gatewayOfflineReason = if (current.activeHostId == hostId) null else current.gatewayOfflineReason,
                gatewaySseConnected = if (current.activeHostId == hostId) false else current.gatewaySseConnected,
            )
        }
        persistCurrentState()
        requestTileUpdate()
    }

    fun openQrDialog() {
        stopGatewayLifecycleLoops()
        _state.update {
            it.copy(
                showQrPairingDialog = true,
                isDeepLinkPairingMode = false,
                pendingPairingUrl = null,
                pairingError = null,
            )
        }
    }

    fun switchToQrScannerForNewPairing() {
        cancelPendingPairing()
        stopGatewayLifecycleLoops()
        _state.update {
            it.copy(
                showQrPairingDialog = true,
                isDeepLinkPairingMode = false,
                pendingPairingUrl = null,
                pairingError = null,
                lastError = null,
            )
        }
    }

    fun dismissPairingError() {
        _state.update { it.copy(pairingError = null) }
    }

    fun closeQrDialog() {
        _state.update {
            it.copy(
                showQrPairingDialog = false,
                isDeepLinkPairingMode = false,
                pendingPairingUrl = null,
                pairingError = null,
            )
        }
        if (!isPairingTrafficPaused && _state.value.activeHost != null) {
            scope.launch { refreshEnvironmentAndProbe() }
        }
    }

    fun handleIncomingDeepLink(raw: String) {
        val parsed = CompanionQRPayload.parse(raw)
        if (parsed == null) {
            _state.update { it.copy(lastError = it.t(L10nKey.QR_INVALID_ERROR)) }
            return
        }
        when (parsed.sourceKind) {
            is CompanionQRPayload.SourceKind.ShirabePairingLink -> {
                stopGatewayLifecycleLoops()
                _state.update {
                    it.copy(
                        showQrPairingDialog = true,
                        isDeepLinkPairingMode = true,
                        pendingPairingUrl = raw,
                        pairingError = null,
                        lastError = null,
                    )
                }
                startNativePairing(raw) {
                    _state.update {
                        it.copy(
                            showQrPairingDialog = false,
                            isDeepLinkPairingMode = false,
                            pendingPairingUrl = null,
                            pairingError = null,
                        )
                    }
                }
            }
            CompanionQRPayload.SourceKind.CompanionBootstrap,
            CompanionQRPayload.SourceKind.PlainGatewayUrl -> {
                importQrString(raw).onFailure { err ->
                    _state.update { it.copy(lastError = err.message) }
                }
            }
        }
    }

    fun importQrString(raw: String): Result<GatewayHostProfile> {
        val parsed = CompanionQRPayload.parse(raw)
            ?: return Result.failure(IllegalArgumentException(_state.value.t(L10nKey.QR_INVALID_ERROR)))

        val existing = _state.value.hosts.firstOrNull {
            it.sanitizedHost.equals(parsed.hostAddress, ignoreCase = true)
        }
        val base = existing ?: GatewayHostProfile(
            displayName = parsed.suggestedName ?: parsed.hostAddress,
            hostAddress = parsed.hostAddress,
        )

        val immediateActiveSsid = if (_state.value.isOnWifi) _state.value.currentSsid else null
        val ssidResolution = HomeWifiSsidResolver.resolveAfterPairing(
            qrSuggestedSsid = parsed.suggestedSsid,
            existingTargetSsids = base.targetSsids,
            activeConnectedSsid = immediateActiveSsid,
        )

        val updated = base.copy(
            hostAddress = parsed.hostAddress,
            webUiPort = parsed.webUiPort,
            webUiUsesHttps = parsed.webUiUsesHttps,
            httpProxyPort = parsed.httpProxyPort ?: base.httpProxyPort,
            gatewayCertFingerprint = parsed.gatewayCertFingerprint ?: base.gatewayCertFingerprint,
            targetSsids = ssidResolution.resolvedSsids,
        )
        upsertHost(updated, bearerToken = parsed.bearerToken, probeAfter = true)
        _state.update { current ->
            current.copy(activeHostId = updated.id)
        }
        persistCurrentState()
        when (ssidResolution.source) {
            HomeSsidResolutionSource.ACTIVE_CONNECTED_WIFI -> {
                showToast("${_state.value.t(L10nKey.PICK_WIFI_AUTO_DETECTED_TOAST)}: ${ssidResolution.autoSelectedSsid}")
            }
            HomeSsidResolutionSource.NEEDS_MANUAL_PICKER -> {
                showToast(_state.value.t(L10nKey.QR_IMPORTED_TOAST))
                scope.launch { resolveMissingHomeSsidOrOpenPicker(updated.id) }
            }
            else -> {
                showToast(_state.value.t(L10nKey.QR_IMPORTED_TOAST))
            }
        }
        return Result.success(updated)
    }

    // MARK: - Wi-Fi SSID Discovery & Intermediate Picker

    fun openSsidPickerForHost(hostId: String) {
        _state.update { it.copy(pendingSsidPickerHostId = hostId) }
        scope.launch { discoverWifiNetworks(triggerActiveScan = false) }
    }

    private suspend fun resolveActiveConnectedWifiSsid(): String? {
        val wifi = healthProber.inspectWifiEnvironment()
        if (!wifi.isOnWifi) return null
        val priv = proxyController.inspectStatus(_state.value.backendPreference)
        val shizukuSsid = if (priv.shizukuBinderAlive && priv.shizukuPermissionGranted) {
            proxyController.readCurrentWifiSsidViaShizuku()
        } else {
            null
        }
        val active = WifiShellOutputParser.sanitizeScannedSsid(shizukuSsid)
            ?: WifiShellOutputParser.sanitizeScannedSsid(wifi.ssid)
            ?: WifiShellOutputParser.sanitizeScannedSsid(_state.value.currentSsid)
        if (active != null) {
            _state.update { it.copy(isOnWifi = true, currentSsid = active) }
        }
        return active
    }

    private suspend fun resolveMissingHomeSsidOrOpenPicker(hostId: String) {
        val host = _state.value.hosts.firstOrNull { it.id == hostId } ?: return
        if (host.normalizedSsids.isNotEmpty()) return

        val activeSsid = resolveActiveConnectedWifiSsid()
        val resolution = HomeWifiSsidResolver.resolveAfterPairing(
            qrSuggestedSsid = null,
            existingTargetSsids = host.targetSsids,
            activeConnectedSsid = activeSsid,
        )
        if (resolution.source == HomeSsidResolutionSource.ACTIVE_CONNECTED_WIFI) {
            _state.update { current ->
                val updatedHosts = current.hosts.map { candidate ->
                    if (candidate.id == hostId && candidate.normalizedSsids.isEmpty()) {
                        candidate.copy(targetSsids = resolution.resolvedSsids)
                    } else {
                        candidate
                    }
                }
                current.copy(hosts = updatedHosts)
            }
            persistCurrentState()
            showToast("${_state.value.t(L10nKey.PICK_WIFI_AUTO_DETECTED_TOAST)}: ${resolution.autoSelectedSsid}")
            refreshEnvironmentAndProbe()
        } else if (resolution.shouldShowPicker) {
            _state.update { it.copy(pendingSsidPickerHostId = hostId) }
            discoverWifiNetworks(triggerActiveScan = false)
        }
    }

    suspend fun discoverWifiNetworks(triggerActiveScan: Boolean = false) {
        _state.update { it.copy(isScanningWifi = true) }
        try {
            val shizukuResult = proxyController.discoverWifiViaShizuku()
            val result = shizukuResult ?: healthProber.discoverWifiViaWifiManager(
                triggerActiveScan = triggerActiveScan,
            )
            _state.update { current ->
                current.copy(
                    wifiDiscovery = result,
                    currentSsid = result.connectedSsid ?: current.currentSsid,
                )
            }
        } finally {
            _state.update { it.copy(isScanningWifi = false) }
        }
    }

    fun savePickedSsidsForHost(hostId: String, selectedSsids: List<String>) {
        val cleanSsids = LinkedHashSet<String>().apply {
            for (raw in selectedSsids) {
                val trimmed = raw.trim()
                if (trimmed.isNotEmpty()) add(trimmed)
            }
        }.toList()

        _state.update { current ->
            val updatedHosts = current.hosts.map { host ->
                if (host.id == hostId) host.copy(targetSsids = cleanSsids) else host
            }
            current.copy(
                hosts = updatedHosts,
                pendingSsidPickerHostId = null,
            )
        }
        persistCurrentState()
        if (cleanSsids.isNotEmpty()) {
            showToast(_state.value.t(L10nKey.PICK_WIFI_SAVED_TOAST))
        }
        scope.launch { refreshEnvironmentAndProbe() }
    }

    fun dismissSsidPicker() {
        _state.update { it.copy(pendingSsidPickerHostId = null) }
    }

    // MARK: - Native 3-Step Kirika Pairing & Auto-Registration

    fun cancelPendingPairing() {
        pairingRunCounter.incrementAndGet()
        pairingJob?.cancel()
        pairingJob = null
        _state.update {
            it.copy(
                isStartingPairing = false,
                pendingPairingSas = null,
                pairingError = null,
            )
        }
    }

    fun startNativePairing(rawUrl: String, onCompleted: () -> Unit) {
        cancelPendingPairing()
        val runId = pairingRunCounter.incrementAndGet()
        stopGatewayLifecycleLoops()
        _state.update {
            it.copy(
                isStartingPairing = true,
                pendingPairingUrl = rawUrl,
                pairingError = null,
                lastError = null,
            )
        }

        pairingJob = scope.launch {
            try {
                val fragment = ParsedKirikaPairingFragment.parse(rawUrl)
                val deviceLabel = collectDeviceMetadata().deviceName
                val pending = rpcClient.beginPairing(
                    fragment = fragment,
                    displayName = "$deviceLabel (Shirabe Linker Android)",
                )
                if (pairingRunCounter.get() != runId) return@launch
                _state.update {
                    it.copy(
                        isStartingPairing = false,
                        pendingPairingSas = pending.sas6Digit,
                    )
                }

                // Poll up to 120 seconds (2s interval) for Mac approval.
                for (attempt in 0 until 60) {
                    delay(2_000L)
                    when (val poll = rpcClient.pollPairingOnce(pending)) {
                        PairingPollStatus.Pending -> continue
                        PairingPollStatus.Rejected -> {
                            if (pairingRunCounter.get() != runId) return@launch
                            _state.update {
                                val msg = it.t(L10nKey.PAIR_REJECTED_ERROR)
                                it.copy(
                                    isStartingPairing = false,
                                    pendingPairingSas = null,
                                    pairingError = msg,
                                    lastError = msg,
                                )
                            }
                            return@launch
                        }
                        is PairingPollStatus.Approved -> {
                            if (pairingRunCounter.get() != runId) return@launch
                            val privKeyId = "pair-priv-${poll.clientId}"
                            vault.writeBytes(privKeyId, pending.privateKeyRaw32)

                            val identity = PairedCompanionIdentity(
                                clientId = poll.clientId,
                                coreInstanceIdHex = fragment.coreInstanceIdHex,
                                coreIdentityPubHex = KirikaCrypto.hexEncode(pending.coreIdentityPub),
                                registrationTier = poll.lockedTier,
                                pairingGeneration = 1L,
                                vaultPrivateKeyId = privKeyId,
                            )

                            val originUri = URI(fragment.hostOrigin)
                            val hostAddr = originUri.host?.removePrefix("[")?.removeSuffix("]").orEmpty()
                            val isHttps = fragment.hostOrigin.startsWith("https://", ignoreCase = true)
                            val webPort = if (originUri.port != -1) originUri.port else if (isHttps) 443 else 80

                            val existing = _state.value.hosts.firstOrNull {
                                it.sanitizedHost.equals(hostAddr, ignoreCase = true)
                            }
                            val base = existing ?: GatewayHostProfile(
                                displayName = hostAddr,
                                hostAddress = hostAddr,
                            )
                            val nonZeroFp = fragment.targetCertFpHex.takeUnless { fp -> fp.all { it == '0' } }
                            val activeSsid = resolveActiveConnectedWifiSsid()
                            val ssidResolution = HomeWifiSsidResolver.resolveAfterPairing(
                                qrSuggestedSsid = fragment.suggestedSsid,
                                existingTargetSsids = base.targetSsids,
                                activeConnectedSsid = activeSsid,
                            )

                            val updated = base.copy(
                                hostAddress = hostAddr,
                                webUiPort = webPort,
                                webUiUsesHttps = isHttps,
                                gatewayCertFingerprint = nonZeroFp ?: base.gatewayCertFingerprint,
                                targetSsids = ssidResolution.resolvedSsids,
                                pairedIdentity = identity,
                            )
                            stopGatewayLifecycleLoops()
                            sseUnsupportedHosts.remove(updated.id)
                            activeSessions.remove(updated.id)
                            standbyRateLimitedUntilMs.set(0L)
                            lifecycleMutex.withLock { lifecycleStateMachine.reset() }
                            upsertHost(updated, probeAfter = false)
                            _state.update {
                                it.copy(
                                    activeHostId = updated.id,
                                    isStartingPairing = false,
                                    pendingPairingSas = null,
                                    showQrPairingDialog = false,
                                    isDeepLinkPairingMode = false,
                                    pendingPairingUrl = null,
                                    pairingError = null,
                                    gatewayLifecycleState = GatewayLifecycleState.IDLE,
                                    gatewayOfflineReason = null,
                                    gatewaySseConnected = false,
                                    lastError = null,
                                )
                            }
                            persistCurrentState()
                            onCompleted()
                            if (ssidResolution.source == HomeSsidResolutionSource.ACTIVE_CONNECTED_WIFI) {
                                showToast(
                                    "${_state.value.t(L10nKey.PAIR_APPROVED_TOAST)} · ${ssidResolution.autoSelectedSsid}",
                                )
                            } else {
                                showToast(_state.value.t(L10nKey.PAIR_APPROVED_TOAST))
                            }
                            syncCompanionRegistration(silent = true, expectedHostId = updated.id)
                            refreshEnvironmentAndProbe()
                            val latestHost = _state.value.hosts.firstOrNull { it.id == updated.id } ?: updated
                            if (latestHost.normalizedSsids.isEmpty() && ssidResolution.shouldShowPicker) {
                                _state.update { it.copy(pendingSsidPickerHostId = latestHost.id) }
                                discoverWifiNetworks(triggerActiveScan = false)
                            }
                            return@launch
                        }
                    }
                }
                if (pairingRunCounter.get() != runId) return@launch
                _state.update {
                    val msg = "Pairing approval timed out after 120 seconds."
                    it.copy(
                        isStartingPairing = false,
                        pendingPairingSas = null,
                        pairingError = msg,
                        lastError = msg,
                    )
                }
            } catch (ce: CancellationException) {
                if (pairingRunCounter.get() == runId) {
                    _state.update { it.copy(isStartingPairing = false, pendingPairingSas = null) }
                }
                throw ce
            } catch (e: Exception) {
                if (pairingRunCounter.get() != runId) return@launch
                val msg = e.message ?: e.javaClass.simpleName
                _state.update {
                    it.copy(
                        isStartingPairing = false,
                        pendingPairingSas = null,
                        pairingError = msg,
                        lastError = msg,
                    )
                }
            }
        }
    }

    suspend fun syncCompanionRegistration(
        silent: Boolean = false,
        observedWifiIpv4: String? = null,
        observedSsid: String? = null,
        expectedHostId: String? = null,
        waitForLock: Boolean = !silent,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!waitForLock) {
            if (!syncMutex.tryLock()) return@withContext false
        } else {
            syncMutex.lock()
        }

        var syncedHostId: String? = null
        try {
            if (isPairingTrafficPaused) return@withContext false
            val current = _state.value
            val host = current.activeHost ?: return@withContext false
            if (expectedHostId != null && host.id != expectedHostId) return@withContext false
            val origin = host.webUiBaseUrl ?: return@withContext false
            if (host.pairedIdentity == null) return@withContext false

            syncedHostId = host.id
            _state.update { it.copy(isSyncingDevice = true) }

            val nowSecs = System.currentTimeMillis() / 1000L
            lastSyncAttemptByHost[host.id] = nowSecs

            val pinnedFp = host.gatewayCertFingerprint.ifEmpty { null }

            val wifi = healthProber.inspectWifiEnvironment()
            val resolvedSsid = resolveCurrentSsid(wifi, _state.value.privilegeStatus)
                ?: observedSsid?.trim()?.takeIf { it.isNotEmpty() }
            val reportedIpv4 = if (wifi.isOnWifi) {
                wifi.localIpv4.ifEmpty { observedWifiIpv4?.trim().orEmpty() }
            } else {
                ""
            }
            val syncedReconnectGen = wifiReconnectGeneration.get()
            val deviceMeta = collectDeviceMetadata()
            val req = SelfRegisterCompanionDeviceRequestDto(
                deviceName = deviceMeta.deviceName,
                deviceModel = deviceMeta.deviceModel,
                osVersion = deviceMeta.osVersion,
                appVersion = BuildConfig.VERSION_NAME,
                currentSsid = resolvedSsid.orEmpty(),
                reportedLanIpv4 = reportedIpv4,
                wantsDhcpRegistration = true,
                requestRelayBootstrap = true,
                deviceKind = deviceMeta.deviceKind,
                modelIdentifier = deviceMeta.modelIdentifier,
                osName = deviceMeta.osName,
                cpuArch = deviceMeta.cpuArch,
                chipName = deviceMeta.chipName,
            )

            var didRefreshAuth = false
            var rateLimitRetries = 0
            var resolvedResp: SelfRegisterCompanionDeviceResponseDto? = null
            while (resolvedResp == null) {
                if (isPairingTrafficPaused) return@withContext false
                try {
                    val session = getOrCreateSession(host, forceRefresh = didRefreshAuth)
                        ?: return@withContext false
                    resolvedResp = rpcClient.selfRegisterCompanionDevice(
                        hostOrigin = origin,
                        pinnedFp = pinnedFp,
                        session = session,
                        request = req,
                    )
                } catch (unauth: KirikaRpcException.Unauthorized) {
                    activeSessions.remove(host.id)
                    if (didRefreshAuth) throw unauth
                    didRefreshAuth = true
                    delay(CompanionRateLimitPolicy.authRetryDelayMs(unauth.retryAfterSeconds))
                    if (isPairingTrafficPaused) return@withContext false
                } catch (httpErr: KirikaRpcException.HttpStatus) {
                    if (httpErr.code == 401 && !didRefreshAuth) {
                        activeSessions.remove(host.id)
                        didRefreshAuth = true
                        delay(CompanionRateLimitPolicy.authRetryDelayMs(null))
                        if (isPairingTrafficPaused) return@withContext false
                    } else {
                        throw httpErr
                    }
                } catch (rl: KirikaRpcException.RateLimited) {
                    if (rateLimitRetries >= CompanionRateLimitPolicy.MAX_SYNC_RATE_LIMIT_RETRIES) {
                        throw rl
                    }
                    rateLimitRetries += 1
                    val waitMs = CompanionRateLimitPolicy.clampRetryAfterSeconds(rl.retryAfterSeconds).toLong() * 1_000L
                    delay(waitMs)
                    if (isPairingTrafficPaused) return@withContext false
                }
            }
            val resp = resolvedResp

            val snap = resp.toSnapshot()
            val boot = resp.relayBootstrap
            val recordedIpv4 = reportedIpv4.trim().ifEmpty { snap.observedPeerIp.trim() }
            if (recordedIpv4.isNotEmpty()) {
                lastReportedIpv4ByHost[host.id] = recordedIpv4
            }
            val recordedSsid = resolvedSsid?.trim().orEmpty()
            if (recordedSsid.isNotEmpty()) {
                lastReportedSsidByHost[host.id] = recordedSsid
            }
            lastSyncedReconnectGenByHost.compute(host.id) { _, prev ->
                maxOf(prev ?: 0L, syncedReconnectGen)
            }

            val latestHost = _state.value.hosts.firstOrNull { it.id == host.id } ?: host
            val updatedHost = latestHost.copy(
                lastRegistration = snap,
                httpProxyPort = boot?.validHttpProxyPort ?: latestHost.httpProxyPort,
                excludedDomains = boot?.excludedDomains?.takeIf { it.isNotEmpty() } ?: latestHost.excludedDomains,
            )
            val freshRelayToken = if (boot?.masqueAvailable == true) {
                boot.relayBearerToken?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            if (freshRelayToken == null) {
                // Never leave stale relay credentials in vault when relay is unavailable.
                vault.delete("relay-token-${host.id}")
            }
            if (resp.eventsPath != null) {
                sseUnsupportedHosts.remove(host.id)
            }
            upsertHost(updatedHost, bearerToken = freshRelayToken, probeAfter = false)
            if (!silent) {
                showToast(_state.value.t(L10nKey.DEVICE_SYNC_PAIRED))
            }

            val lifecycleNow = lifecycleMutex.withLock { lifecycleStateMachine.state }
            if (wifi.isOnWifi &&
                updatedHost.matchesWifiSsid(resolvedSsid) &&
                lifecycleNow != GatewayLifecycleState.STANDBY_PAUSED &&
                lifecycleNow != GatewayLifecycleState.REVOKED
            ) {
                ensureGatewaySseSubscribed(host.id)
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: KirikaRpcException.Unimplemented) {
            syncedHostId?.let { hostId ->
                val currentGen = wifiReconnectGeneration.get()
                lastSyncedReconnectGenByHost.compute(hostId) { _, prev ->
                    maxOf(prev ?: 0L, currentGen)
                }
            }
            if (!silent) {
                _state.update { it.copy(lastError = KirikaRpcException.Unimplemented().message) }
            }
            false
        } catch (rl: KirikaRpcException.RateLimited) {
            val backoffMs = CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(rl.retryAfterSeconds)
            standbyRateLimitedUntilMs.set(System.currentTimeMillis() + backoffMs)
            syncedHostId?.let { hostId ->
                clearCachedRelayCredentialsForHost(hostId)
            }
            if (!silent) {
                _state.update { it.copy(lastError = rl.message ?: "HTTP 429 RateLimited") }
            }
            false
        } catch (e: Exception) {
            syncedHostId?.let { hostId ->
                activeSessions.remove(hostId)
                // Never keep stale relay credentials across refresh failures.
                clearCachedRelayCredentialsForHost(hostId)
            }
            if (!silent) {
                _state.update { it.copy(lastError = e.message ?: e.javaClass.simpleName) }
            }
            false
        } finally {
            _state.update { it.copy(isSyncingDevice = false) }
            syncMutex.unlock()
        }
    }

    // MARK: - Bidirectional Gateway Lifecycle SSE & Standby Auto-Resume

    private fun collectDeviceMetadata(): CompanionDeviceMetadata {
        val smallestWidthDp = runCatching {
            appContext.resources.configuration.smallestScreenWidthDp
        }.getOrDefault(0)
        val pm = appContext.packageManager
        val hasTabletFeature = runCatching {
            pm.hasSystemFeature("android.hardware.type.tablet") ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 &&
                    pm.hasSystemFeature(PackageManager.FEATURE_PC))
        }.getOrDefault(false)
        val socManufacturer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER
        } else {
            null
        }
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL
        } else {
            null
        }
        return DeviceMetadataClassifier.buildMetadata(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            device = Build.DEVICE,
            release = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
            socManufacturer = socManufacturer,
            socModel = socModel,
            hardware = Build.HARDWARE,
            smallestScreenWidthDp = smallestWidthDp,
            hasTabletFeature = hasTabletFeature,
        )
    }

    private suspend fun getOrCreateSession(
        host: GatewayHostProfile,
        forceRefresh: Boolean = false,
    ): ActiveKirikaSession? {
        val origin = host.webUiBaseUrl ?: return null
        val identity = host.pairedIdentity ?: return null
        val privKeyRaw = vault.readBytes(identity.vaultPrivateKeyId) ?: return null
        val pinnedFp = host.gatewayCertFingerprint.ifEmpty { null }
        val nowSecs = System.currentTimeMillis() / 1000L
        if (!forceRefresh) {
            val existing = activeSessions[host.id]
            if (existing != null &&
                nowSecs + existing.clockOffsetSecs < existing.expiresUnixSecs - 15L
            ) {
                return existing
            }
        } else {
            activeSessions.remove(host.id)
        }
        return rpcClient.performHandshake(
            hostOrigin = origin,
            pinnedFp = pinnedFp,
            identity = identity,
            privateKeyRaw32 = privKeyRaw,
        ).also { activeSessions[host.id] = it }
    }

    private fun clearCachedRelayCredentialsForHost(hostId: String) {
        vault.delete("relay-token-$hostId")
        _state.update { current ->
            val updatedHosts = current.hosts.map { candidate ->
                if (candidate.id == hostId && candidate.lastRegistration != null) {
                    candidate.copy(lastRegistration = candidate.lastRegistration.withoutCachedRelayCredentials())
                } else {
                    candidate
                }
            }
            current.copy(hosts = updatedHosts)
        }
        persistCurrentState()
    }

    private fun stopGatewaySse() {
        sseJob?.cancel()
        sseJob = null
        sseHostId = null
        _state.update { it.copy(gatewaySseConnected = false) }
    }

    private fun stopStandbyHealthPolling() {
        standbyHealthJob?.cancel()
        standbyHealthJob = null
        standbyHealthHostId = null
    }

    private fun stopGatewayLifecycleLoops() {
        stopGatewaySse()
        stopStandbyHealthPolling()
    }

    private fun ensureGatewaySseSubscribed(hostId: String) {
        if (isPairingTrafficPaused) return
        if (hostId in sseUnsupportedHosts) return
        if (sseJob?.isActive == true && sseHostId == hostId) return

        stopGatewaySse()
        sseHostId = hostId
        sseJob = scope.launch {
            var backoffMs = 1_000L
            var forceHandshakeNext = false
            try {
                while (isActive) {
                    if (isPairingTrafficPaused) break
                    val host = _state.value.hosts.firstOrNull { it.id == hostId } ?: break
                    if (_state.value.activeHost?.id != hostId || host.pairedIdentity == null) break
                    val origin = host.webUiBaseUrl ?: break
                    val lifecycleNow = lifecycleMutex.withLock { lifecycleStateMachine.state }
                    if (lifecycleNow == GatewayLifecycleState.STANDBY_PAUSED ||
                        lifecycleNow == GatewayLifecycleState.REVOKED
                    ) {
                        break
                    }
                    if (!_state.value.isOnTargetNetwork) break

                    val pinnedFp = host.gatewayCertFingerprint.ifEmpty { null }
                    val eventsPath = host.lastRegistration?.effectiveEventsPath ?: DEFAULT_COMPANION_EVENTS_PATH
                    var rateLimitedRetryAfter: Int? = null
                    val session = try {
                        getOrCreateSession(host, forceRefresh = forceHandshakeNext)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (rl: KirikaRpcException.RateLimited) {
                        rateLimitedRetryAfter = rl.retryAfterSeconds
                        null
                    } catch (_: Exception) {
                        null
                    }
                    forceHandshakeNext = false

                    if (rateLimitedRetryAfter != null) {
                        _state.update { it.copy(gatewaySseConnected = false) }
                        val waitMs = CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(rateLimitedRetryAfter)
                        delay(waitMs)
                        backoffMs = maxOf(backoffMs * 2L, waitMs).coerceAtMost(60_000L)
                        continue
                    }

                    if (session == null) {
                        _state.update { it.copy(gatewaySseConnected = false) }
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
                        continue
                    }

                    val streamResult = try {
                        rpcClient.streamCompanionEvents(
                            hostOrigin = origin,
                            pinnedFp = pinnedFp,
                            session = session,
                            eventsPath = eventsPath,
                            onConnected = {
                                backoffMs = 1_000L
                                lifecycleMutex.withLock { lifecycleStateMachine.onSseConnected() }
                                _state.update {
                                    it.copy(
                                        gatewaySseConnected = true,
                                        gatewayLifecycleState = lifecycleStateMachine.state,
                                    )
                                }
                            },
                            onEvent = { event ->
                                handleGatewaySseEvent(hostId, event)
                            },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        CompanionSseStreamResult.Ended
                    }

                    _state.update { it.copy(gatewaySseConnected = false) }
                    if (isPairingTrafficPaused) break

                    val afterState = lifecycleMutex.withLock { lifecycleStateMachine.state }
                    if (afterState == GatewayLifecycleState.STANDBY_PAUSED ||
                        afterState == GatewayLifecycleState.REVOKED
                    ) {
                        break
                    }

                    when (streamResult) {
                        is CompanionSseStreamResult.Unauthorized -> {
                            activeSessions.remove(hostId)
                            forceHandshakeNext = true
                            // Wait >= 1.2s (or Retry-After) so re-handshake clears Gateway's 1,000ms backoff_base_ms.
                            delay(CompanionRateLimitPolicy.authRetryDelayMs(streamResult.retryAfterSeconds))
                        }
                        is CompanionSseStreamResult.RateLimited -> {
                            val waitMs = CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(
                                streamResult.retryAfterSeconds,
                            )
                            delay(waitMs)
                            backoffMs = maxOf(backoffMs * 2L, waitMs).coerceAtMost(60_000L)
                        }
                        CompanionSseStreamResult.Unimplemented -> {
                            sseUnsupportedHosts.add(hostId)
                            break
                        }
                        CompanionSseStreamResult.Ended,
                        is CompanionSseStreamResult.HttpError -> {
                            delay(backoffMs)
                            backoffMs = (backoffMs * 2L).coerceAtMost(15_000L)
                        }
                    }
                }
            } finally {
                if (sseHostId == hostId) {
                    _state.update { it.copy(gatewaySseConnected = false) }
                }
            }
        }
    }

    private suspend fun handleGatewaySseEvent(
        hostId: String,
        event: CompanionGatewaySseEvent,
    ) {
        val currentState = _state.value
        val host = currentState.hosts.firstOrNull { it.id == hostId } ?: return
        val actions = lifecycleMutex.withLock {
            lifecycleStateMachine.onSseEvent(
                event = event,
                userWantsProxyEnabled = currentState.userWantsProxyEnabled,
                isOnHomeWifi = currentState.isOnWifi && host.matchesWifiSsid(currentState.currentSsid),
            )
        }
        syncLifecycleUiState()
        if (actions.isNotEmpty()) {
            // Execute lifecycle actions on an independent scope job so cancelling sseJob
            // during STANDBY_PAUSED or REVOKED never cancels in-flight proxy clearing or notices.
            scope.launch {
                actionExecutionMutex.withLock {
                    executeLifecycleActions(hostId, actions)
                }
            }
        }
    }

    private sealed class StandbyProbeResult {
        data object Resumed : StandbyProbeResult()
        data object StillOffline : StandbyProbeResult()
        data class RateLimited(val retryAfterSeconds: Int) : StandbyProbeResult()
    }

    private fun ensureStandbyHealthPolling(hostId: String) {
        if (isPairingTrafficPaused) return
        if (standbyHealthJob?.isActive == true && standbyHealthHostId == hostId) return
        val expectReturn = lifecycleStateMachine.lastExpectReturn
        val graceMs = lifecycleStateMachine.lastGraceMs
        startStandbyHealthPolling(hostId = hostId, expectReturn = expectReturn, graceMs = graceMs)
    }

    private fun startStandbyHealthPolling(
        hostId: String,
        expectReturn: Boolean,
        graceMs: Long,
    ) {
        if (isPairingTrafficPaused) return
        stopStandbyHealthPolling()
        standbyHealthHostId = hostId
        standbyHealthJob = scope.launch {
            // Respect the gateway's grace_ms shutdown window before the first /health probe.
            val initialDelayMs = maxOf(graceMs + 500L, 1_500L)
            delay(initialDelayMs)

            var pollDelayMs = if (expectReturn) 2_000L else 4_000L
            val maxDelayMs = if (expectReturn) 5_000L else 10_000L

            while (isActive) {
                if (isPairingTrafficPaused) break
                val lifecycleNow = lifecycleMutex.withLock { lifecycleStateMachine.state }
                if (lifecycleNow != GatewayLifecycleState.STANDBY_PAUSED) break
                val host = _state.value.hosts.firstOrNull { it.id == hostId } ?: break
                if (_state.value.activeHost?.id != hostId || host.pairedIdentity == null) break

                when (val result = probeStandbyHealthOnce(hostId)) {
                    StandbyProbeResult.Resumed -> break
                    is StandbyProbeResult.RateLimited -> {
                        val waitMs = maxOf(
                            pollDelayMs,
                            CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(result.retryAfterSeconds),
                        )
                        delay(waitMs)
                        pollDelayMs = maxOf(
                            pollDelayMs + 1_500L,
                            CompanionRateLimitPolicy.MIN_BACKGROUND_RATE_LIMIT_BACKOFF_MS,
                        ).coerceAtMost(maxOf(maxDelayMs, CompanionRateLimitPolicy.MIN_BACKGROUND_RATE_LIMIT_BACKOFF_MS))
                    }
                    StandbyProbeResult.StillOffline -> {
                        delay(pollDelayMs)
                        pollDelayMs = (pollDelayMs + 1_500L).coerceAtMost(maxDelayMs)
                    }
                }
            }
        }
    }

    private suspend fun probeStandbyHealthOnce(hostId: String): StandbyProbeResult {
        if (isPairingTrafficPaused) return StandbyProbeResult.StillOffline
        val lifecycleNow = lifecycleMutex.withLock { lifecycleStateMachine.state }
        if (lifecycleNow != GatewayLifecycleState.STANDBY_PAUSED) return StandbyProbeResult.StillOffline

        val host = _state.value.hosts.firstOrNull { it.id == hostId } ?: return StandbyProbeResult.StillOffline
        val origin = host.webUiBaseUrl ?: return StandbyProbeResult.StillOffline
        if (host.pairedIdentity == null) return StandbyProbeResult.StillOffline

        val wifi = healthProber.inspectWifiEnvironment()
        if (!wifi.isOnWifi) return StandbyProbeResult.StillOffline
        val priv = proxyController.inspectStatus(_state.value.backendPreference)
        val resolvedSsid = resolveCurrentSsid(wifi, priv)
        val isOnHomeWifi = host.matchesWifiSsid(resolvedSsid)
        if (!isOnHomeWifi) return StandbyProbeResult.StillOffline

        val pinnedFp = host.gatewayCertFingerprint.ifEmpty { null }
        val session = try {
            getOrCreateSession(host, forceRefresh = false)
        } catch (ce: CancellationException) {
            throw ce
        } catch (rl: KirikaRpcException.RateLimited) {
            val backoffMs = CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(rl.retryAfterSeconds)
            standbyRateLimitedUntilMs.set(System.currentTimeMillis() + backoffMs)
            return StandbyProbeResult.RateLimited(rl.retryAfterSeconds)
        } catch (_: Exception) {
            null
        } ?: return StandbyProbeResult.StillOffline

        var outcome = rpcClient.probeGatewayHealth(
            hostOrigin = origin,
            pinnedFp = pinnedFp,
            session = session,
        )
        if (outcome is GatewayHealthProbeOutcome.Unauthorized) {
            // Re-handshake P-256 session using stored Keystore identity keypair — NEVER re-pair!
            // Wait >= 1.2s (or Retry-After) first so we never collide with Gateway's 1,000ms backoff_base_ms.
            activeSessions.remove(hostId)
            delay(CompanionRateLimitPolicy.authRetryDelayMs(outcome.retryAfterSeconds))
            if (isPairingTrafficPaused) return StandbyProbeResult.StillOffline
            val refreshedSession = try {
                getOrCreateSession(host, forceRefresh = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (rl: KirikaRpcException.RateLimited) {
                val backoffMs = CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(rl.retryAfterSeconds)
                standbyRateLimitedUntilMs.set(System.currentTimeMillis() + backoffMs)
                return StandbyProbeResult.RateLimited(rl.retryAfterSeconds)
            } catch (_: Exception) {
                null
            } ?: return StandbyProbeResult.StillOffline
            outcome = rpcClient.probeGatewayHealth(
                hostOrigin = origin,
                pinnedFp = pinnedFp,
                session = refreshedSession,
            )
        }

        return when (val finalOutcome = outcome) {
            is GatewayHealthProbeOutcome.Online -> {
                standbyRateLimitedUntilMs.set(0L)
                val actions = lifecycleMutex.withLock {
                    lifecycleStateMachine.onHealthProbeResult(
                        health = finalOutcome.status,
                        userWantsProxyEnabled = _state.value.userWantsProxyEnabled,
                        isOnHomeWifi = isOnHomeWifi,
                    )
                }
                syncLifecycleUiState()
                if (actions.isNotEmpty()) {
                    // Execute resume actions on an independent scope job so cancelling
                    // standbyHealthJob never cancels SelfRegisterCompanionDevice or applyProxy.
                    scope.launch {
                        actionExecutionMutex.withLock {
                            executeLifecycleActions(hostId, actions)
                        }
                    }
                }
                StandbyProbeResult.Resumed
            }
            is GatewayHealthProbeOutcome.RateLimited -> {
                val backoffMs = CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(finalOutcome.retryAfterSeconds)
                standbyRateLimitedUntilMs.set(System.currentTimeMillis() + backoffMs)
                _state.update {
                    it.copy(
                        lastProbe = HealthProbeSnapshot(
                            reachable = false,
                            latencyMs = null,
                            detail = "Standby /health: HTTP 429 (Retry-After: ${finalOutcome.retryAfterSeconds}s)",
                        ),
                    )
                }
                StandbyProbeResult.RateLimited(finalOutcome.retryAfterSeconds)
            }
            is GatewayHealthProbeOutcome.Offline -> {
                _state.update {
                    it.copy(
                        lastProbe = HealthProbeSnapshot(
                            reachable = false,
                            latencyMs = null,
                            detail = "Standby /health: ${finalOutcome.detail}",
                        ),
                    )
                }
                StandbyProbeResult.StillOffline
            }
            is GatewayHealthProbeOutcome.Unauthorized,
            GatewayHealthProbeOutcome.Unimplemented -> StandbyProbeResult.StillOffline
        }
    }

    private suspend fun executeLifecycleActions(
        hostId: String,
        actions: List<GatewayLifecycleAction>,
    ) {
        for (action in actions) {
            when (action) {
                GatewayLifecycleAction.ClearSystemProxy -> {
                    val pref = _state.value.backendPreference
                    val priv = proxyController.inspectStatus(pref)
                    if (priv.isReady) {
                        proxyController.clearProxy(pref)
                    }
                    val updatedPriv = proxyController.inspectStatus(pref)
                    _state.update { it.copy(privilegeStatus = updatedPriv) }
                    requestTileUpdate()
                }
                GatewayLifecycleAction.ClearCachedRelayState -> {
                    clearCachedRelayCredentialsForHost(hostId)
                }
                GatewayLifecycleAction.DeletePairingCredentials -> {
                    stopGatewayLifecycleLoops()
                    val doomed = _state.value.hosts.firstOrNull { it.id == hostId }
                    doomed?.pairedIdentity?.vaultPrivateKeyId?.let { vault.delete(it) }
                    vault.delete("relay-token-$hostId")
                    activeSessions.remove(hostId)
                    sseUnsupportedHosts.remove(hostId)
                    lastReportedIpv4ByHost.remove(hostId)
                    lastReportedSsidByHost.remove(hostId)
                    lastSyncAttemptByHost.remove(hostId)
                    lastSyncedReconnectGenByHost.remove(hostId)
                    selfHeal.reset()
                    _state.update { current ->
                        val updatedHosts = current.hosts.map { candidate ->
                            if (candidate.id == hostId) {
                                candidate.copy(pairedIdentity = null, lastRegistration = null)
                            } else {
                                candidate
                            }
                        }
                        current.copy(
                            hosts = updatedHosts,
                            userWantsProxyEnabled = false,
                            selfHealPhase = selfHeal.phase,
                            gatewayLifecycleState = GatewayLifecycleState.REVOKED,
                            gatewayOfflineReason = GatewayOfflineReason.REVOKED,
                            gatewaySseConnected = false,
                        )
                    }
                    persistCurrentState()
                    stopMonitorService()
                    requestTileUpdate()
                }
                GatewayLifecycleAction.ShowRevokedNotice -> {
                    val notice = _state.value.t(L10nKey.GATEWAY_PAIRING_REVOKED_NOTICE)
                    _state.update { it.copy(lastError = notice) }
                    showToast(notice)
                }
                is GatewayLifecycleAction.EnterStandbyAndProbeHealth -> {
                    stopGatewaySse()
                    _state.update {
                        it.copy(
                            gatewayLifecycleState = GatewayLifecycleState.STANDBY_PAUSED,
                            gatewayOfflineReason = action.reason,
                            gatewaySseConnected = false,
                        )
                    }
                    requestTileUpdate()
                    startStandbyHealthPolling(
                        hostId = hostId,
                        expectReturn = action.expectReturn,
                        graceMs = action.graceMs,
                    )
                }
                is GatewayLifecycleAction.RefreshRegistrationAndResume -> {
                    stopStandbyHealthPolling()
                    val synced = syncCompanionRegistration(
                        silent = true,
                        expectedHostId = hostId,
                        waitForLock = true,
                    )
                    if (!synced) {
                        val fallbackActions = lifecycleMutex.withLock {
                            lifecycleStateMachine.onResumeRefreshFailed()
                        }
                        syncLifecycleUiState()
                        executeLifecycleActions(hostId, fallbackActions)
                        return
                    }

                    val pref = _state.value.backendPreference
                    val wifi = healthProber.inspectWifiEnvironment()
                    val priv = proxyController.inspectStatus(pref)
                    val resolvedSsid = resolveCurrentSsid(wifi, priv)
                    val latestHost = _state.value.hosts.firstOrNull { it.id == hostId }
                    val stillOnHomeWifi = latestHost != null &&
                        wifi.isOnWifi &&
                        latestHost.matchesWifiSsid(resolvedSsid)

                    if (latestHost != null && _state.value.userWantsProxyEnabled && stillOnHomeWifi && priv.isReady) {
                        val spec = ProxySpec.fromProfile(latestHost).getOrNull()
                        if (spec != null) {
                            val res = proxyController.applyProxy(spec, pref)
                            if (!res.success) {
                                _state.update { it.copy(lastError = res.errorMessage) }
                            }
                        }
                    }

                    selfHeal.reset()
                    val finalPriv = proxyController.inspectStatus(pref)
                    _state.update {
                        it.copy(
                            isOnWifi = wifi.isOnWifi,
                            currentSsid = resolvedSsid,
                            privilegeStatus = finalPriv,
                            selfHealPhase = SelfHealStateMachine.Phase.HEALTHY,
                            gatewayLifecycleState = GatewayLifecycleState.CONNECTED,
                            gatewayOfflineReason = null,
                        )
                    }
                    if (stillOnHomeWifi && latestHost?.pairedIdentity != null) {
                        ensureGatewaySseSubscribed(hostId)
                    }
                    requestTileUpdate()
                }
            }
        }
    }

    private suspend fun syncLifecycleUiState() {
        val (lifeState, reason) = lifecycleMutex.withLock {
            lifecycleStateMachine.state to lifecycleStateMachine.lastOfflineReason
        }
        _state.update {
            it.copy(
                gatewayLifecycleState = lifeState,
                gatewayOfflineReason = reason,
            )
        }
    }

    suspend fun downloadGatewayCaCertificate(): Result<ByteArray> {
        val host = _state.value.activeHost
            ?: return Result.failure(IllegalStateException("No active Mac Gateway host."))
        val url = host.gatewayCaDownloadUrl
            ?: return Result.failure(IllegalStateException("Invalid Gateway CA URL."))
        return runCatching {
            rpcClient.downloadCertificateBytes(
                url = url,
                pinnedFp = host.gatewayCertFingerprint.ifEmpty { null },
            )
        }
    }

    // MARK: - Settings & App Icon Switching

    fun updateTheme(scheme: ShirabeThemeScheme) {
        _state.update { it.copy(themeScheme = scheme) }
        persistCurrentState()
    }

    fun updateLocale(locale: CompanionLocale) {
        _state.update { it.copy(locale = locale) }
        persistCurrentState()
    }

    fun updateBackendPreference(pref: ProxyBackendPreference) {
        _state.update { it.copy(backendPreference = pref) }
        persistCurrentState()
        scope.launch { refreshPrivilegeStatus() }
    }

    fun switchAppIcon(variant: AppIconVariant) {
        runCatching {
            iconManager.setIcon(variant)
            _state.update { it.copy(selectedIcon = variant) }
            showToast(_state.value.t(L10nKey.ICON_SWITCHED_TOAST))
        }.onFailure { err ->
            _state.update { it.copy(lastError = err.message ?: "Failed to switch app icon.") }
        }
    }

    // MARK: - Service & Quick Tile Helpers

    private fun startMonitorService() {
        val intent = Intent(appContext, GatewayMonitorService::class.java).apply {
            action = GatewayMonitorService.ACTION_START
        }
        runCatching { ContextCompat.startForegroundService(appContext, intent) }
    }

    private fun stopMonitorService() {
        val intent = Intent(appContext, GatewayMonitorService::class.java).apply {
            action = GatewayMonitorService.ACTION_STOP
        }
        runCatching { appContext.stopService(intent) }
    }

    private fun requestTileUpdate() {
        runCatching {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, GatewayQuickTileService::class.java),
            )
        }
    }
}
