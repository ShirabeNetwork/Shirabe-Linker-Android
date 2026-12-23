package network.shirabe.linker.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.withTimeoutOrNull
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
import network.shirabe.linker.core.GatewayWakeupMatcher
import network.shirabe.linker.core.HealthProbeSnapshot
import network.shirabe.linker.core.LanMembership
import network.shirabe.linker.core.LanMembershipPolicy
import network.shirabe.linker.core.WakeupAction
import network.shirabe.linker.core.entryFor
import network.shirabe.linker.core.normalizeGatewayPin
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
import network.shirabe.linker.core.ShirabePalette
import network.shirabe.linker.core.ShirabeThemeScheme
import network.shirabe.linker.core.WifiDiscoveryResult
import network.shirabe.linker.core.WifiShellOutputParser
import network.shirabe.linker.data.AppPreferencesStore
import network.shirabe.linker.data.PersistedAppConfig
import network.shirabe.linker.data.SecureVault
import network.shirabe.linker.data.VaultRelayLeaseStore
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
    /** Only the user's own "off" sets this, not a failure or a revocation. Pairing then leaves it off. */
    val userExplicitlyDisabledProxy: Boolean = false,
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
            return isOnWifi && gatewayLifecycleState != GatewayLifecycleState.LEFT_REGISTERED_LAN &&
                (host.matchesWifiSsid(currentSsid) || (currentSsid == null && host.pairedIdentity != null &&
                    gatewayLifecycleState == GatewayLifecycleState.CONNECTED))
        }

    fun t(key: L10nKey): String = L10n.tr(key, locale)

    /**
     * The message after a successful sync. A sync updates the device entry on the Mac, which says
     * nothing about the traffic.
     */
    val syncMessageKey: L10nKey
        get() = when {
            !userWantsProxyEnabled -> L10nKey.DEVICE_SYNC_PROXY_OFF
            privilegeStatus.isGlobalProxyActive -> L10nKey.DEVICE_SYNC_PAIRED
            !privilegeStatus.isReady -> L10nKey.DEVICE_SYNC_PROXY_NEEDS_PERMISSION
            else -> L10nKey.DEVICE_SYNC_PROXY_OFF
        }

    /** The user's own choice for the proxy switch. */
    fun withProxyChoice(enabled: Boolean): GatewayUiState =
        copy(userWantsProxyEnabled = enabled, userExplicitlyDisabledProxy = !enabled)

    /** The Mac ended the pairing with [hostId]. */
    fun withPairingRevoked(hostId: String): GatewayUiState = copy(
        hosts = hosts.map { if (it.id == hostId) it.copy(pairedIdentity = null, lastRegistration = null) else it },
        userWantsProxyEnabled = false,
    )

    /**
     * A new pairing was approved. It turns the proxy on, because a paired phone whose traffic bypasses
     * the Mac looks connected but is not. If the user turned the proxy off, it stays off.
     */
    fun withProxyOnAfterPairing(): GatewayUiState =
        copy(userWantsProxyEnabled = userWantsProxyEnabled || !userExplicitlyDisabledProxy)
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
    private val registrar: CompanionRegistrar = CompanionRegistrar(VaultRelayLeaseStore(vault)),
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val control = Mutex()
    private val selfHeal = SelfHealStateMachine()
    private val pairingRunCounter = AtomicLong(0L)
    private val browser = GatewayNsdBrowser(appContext)
    @Volatile private var link: GatewayLink? = null
    private var rejectedLink: LinkKey? = null

    private data class LinkKey(
        val id: String,
        val origin: String?,
        val pin: String,
        val identity: PairedCompanionIdentity?,
        val wifi: WifiEnvironmentSnapshot,
    )

    private class GatewayLink(val key: LinkKey, val rpc: KirikaRpcClient) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wifi get() = key.wifi
        val id get() = key.id
        val lifecycle = GatewayLifecycleStateMachine()
        val auth = Mutex()
        @Volatile var session: ActiveKirikaSession? = null
        var verified = false
        var probe: Job? = null
        var registration: Deferred<Boolean>? = null
        var lastAttemptSecs: Long? = null
        var retryAtMs = 0L
        var sseUnsupported = false
        var sseJob: Job? = null
        var standbyHealthJob: Job? = null
        /** Configuration generation in the last signed status on this link. */
        var generation: Long? = null
    }

    private val monitorServiceRunning = AtomicBoolean(false)

    /**
     * `true` while interactive pairing (or the QR / deep-link pairing dialog) is active.
     * Pauses background SSE, standby `/health` probes, and periodic heartbeat traffic so
     * stale identities never trigger `401`/`429` collisions against the gateway during pairing.
     */
    private val isPairingTrafficPaused: Boolean
        get() {
            val s = _state.value
            return s.isStartingPairing || s.pendingPairingSas != null || s.showQrPairingDialog ||
                replacedPairing?.isActive == true
        }

    /** Runs while the Mac ends the pairing that a new one replaced. The new one registers after it. */
    @Volatile private var replacedPairing: Job? = null

    val isMonitorServiceActive: Boolean
        get() = monitorServiceRunning.get()

    fun setMonitorServiceActive(active: Boolean) {
        monitorServiceRunning.set(active)
    }

    private var pairingJob: Job? = null
    private var toastJob: Job? = null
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
            observeDefaultNetwork()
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
            userExplicitlyDisabledProxy = persisted.userExplicitlyDisabledProxy,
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
                userExplicitlyDisabledProxy = s.userExplicitlyDisabledProxy,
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
                        it.withProxyChoice(true).copy(
                            userWantsProxyEnabled = false,
                            lastError = "Missing WRITE_SECURE_SETTINGS / Shizuku permission. Authorize Shizuku or run: ${ProxySpec.ADB_GRANT_COMMAND}",
                        )
                    }
                    persistCurrentState()
                    return
                }
                _state.update { it.withProxyChoice(true) }
                persistCurrentState()
                startMonitorService()
                reconcileProxyAndProbe(forceApplyIfHealthy = true)
            } else {
                _state.update { it.withProxyChoice(false) }
                selfHeal.reset()
                _state.update {
                    it.copy(
                        selfHealPhase = selfHeal.phase,
                        lastProbe = selfHeal.lastProbe,
                    )
                }
                persistCurrentState()
                val res = control.withLock { proxyController.clearProxy(_state.value.backendPreference) }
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
        _state.update { it.withProxyChoice(false).copy(isBusy = true, lastError = null) }
        selfHeal.reset()
        persistCurrentState()
        try {
            val res = control.withLock { proxyController.clearProxy(_state.value.backendPreference) }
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

    // The coordinator outlives both Activity and foreground service. Use one default-network
    // observer so a cellular handoff is seen even when the previous Wi-Fi is still associated.
    private fun observeDefaultNetwork() {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = changed()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = changed()
            override fun onLost(network: Network) = changed(network)

            private fun changed(lost: Network? = null) {
                scope.launch { reconcileProxyAndProbe(networkEvent = true, lost = lost) }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    suspend fun handleAppForegroundResume() {
        refreshPrivilegeStatus()
        reconcileProxyAndProbe(foreground = true)
    }

    suspend fun refreshEnvironmentAndProbe() = reconcileProxyAndProbe()

    private suspend fun resolveCurrentSsid(
        wifi: WifiEnvironmentSnapshot,
        priv: ProxyPrivilegeStatus,
    ): String? = if (wifi.isOnWifi && wifi.ssid == null &&
        priv.shizukuBinderAlive && priv.shizukuPermissionGranted
    ) {
        proxyController.readCurrentWifiSsidViaShizuku()
    } else {
        wifi.ssid
    }

    private fun WifiEnvironmentSnapshot.membership(host: GatewayHostProfile, verified: Boolean?) =
        LanMembershipPolicy.evaluate(
            isOnWifi, ssid, localIpv4, prefixLength, host.normalizedSsids, host.sanitizedHost,
            host.registeredLanCidr, verified,
        )

    /** Only local decisions and writes take this lock. TCP, TLS and HTTP always run outside. */
    private suspend fun reconcileProxyAndProbe(
        forceApplyIfHealthy: Boolean = false,
        networkEvent: Boolean = false,
        foreground: Boolean = false,
        lost: Network? = null,
    ) = withContext(Dispatchers.IO) {
        control.withLock {
            val raw = healthProber.inspectWifiEnvironment()
            val device = if (lost != null && lost == raw.network) {
                WifiEnvironmentSnapshot(false, null, "")
            } else raw
            val previous = link
            // Clear on a new Android Network before even attempting to read a redacted SSID.
            if (previous != null && previous.wifi.copy(ssid = device.ssid) != device) {
                leaveLan(previous.id)
            }
            device
        }.let { device ->
            // Shizuku may have to bind a service. Do not block a newer departure callback on it.
            val ssid = resolveCurrentSsid(device, _state.value.privilegeStatus)
            control.withLock {
                val now = healthProber.inspectWifiEnvironment()
                if (now != device && (lost == null || now.network != lost)) return@withLock
                reconcileLink(device.copy(ssid = ssid), forceApplyIfHealthy, networkEvent, foreground)
            }
        }
    }

    private suspend fun reconcileLink(
        wifi: WifiEnvironmentSnapshot,
        forceApplyIfHealthy: Boolean,
        networkEvent: Boolean,
        foreground: Boolean,
    ) {
        val host = _state.value.activeHost
        _state.update { it.copy(isOnWifi = wifi.isOnWifi, currentSsid = wifi.ssid, localIpv4 = wifi.localIpv4) }
        if (host == null || host.sanitizedHost.isEmpty()) {
            stopGatewayLifecycleLoops()
            if (_state.value.userWantsProxyEnabled && _state.value.privilegeStatus.isGlobalProxyActive) clearSystemProxy()
            return
        }
        if (_state.value.gatewayLifecycleState == GatewayLifecycleState.REVOKED) return
        val paired = host.pairedIdentity != null
        val key = LinkKey(host.id, host.webUiBaseUrl, host.gatewayCertFingerprint, host.pairedIdentity, wifi)
        if (rejectedLink != key) rejectedLink = null
        val membership = wifi.membership(host, if (rejectedLink == key) false else null)
        val outside = if (paired) {
            membership is LanMembership.LEFT_REGISTERED_LAN ||
                LanMembershipPolicy.subnet(wifi.localIpv4, wifi.prefixLength) == null ||
                !host.webUiUsesHttps || normalizeGatewayPin(host.gatewayCertFingerprint) == null
        } else {
            !wifi.isOnWifi || !host.matchesWifiSsid(wifi.ssid)
        }
        if (outside || wifi.network == null) {
            if (_state.value.gatewayLifecycleState != GatewayLifecycleState.LEFT_REGISTERED_LAN ||
                link != null || _state.value.privilegeStatus.isGlobalProxyActive
            ) leaveLan(host.id)
            return
        }
        if (isPairingTrafficPaused || _state.value.activeHost?.id != host.id) return

        val existing = link
        if (existing == null || existing.key != key) {
            if (existing != null) leaveLan(existing.id)
            val next = GatewayLink(key, rpcClient.onNetwork(wifi.network))
            link = next
            _state.update {
                it.copy(
                    gatewayLifecycleState = GatewayLifecycleState.IDLE,
                    gatewayOfflineReason = null,
                    gatewaySseConnected = false,
                    lastProbe = null,
                )
            }
            startBrowser(next)
            if (paired) {
                // On process restart the system-wide setting can outlive our verified link.
                if (_state.value.privilegeStatus.isGlobalProxyActive) clearSystemProxy()
                suspendRelay(host.id)
                register(next)
            } else {
                startProbe(next, host, forceApplyIfHealthy, foreground)
            }
            return
        }
        if (existing.lifecycle.state.paused) {
            if (_state.value.privilegeStatus.isGlobalProxyActive) clearSystemProxy()
            return
        }
        if (existing.registration?.isActive == true) return
        if (forceApplyIfHealthy && paired) {
            register(existing)
        } else if (!networkEvent) {
            startProbe(existing, host, forceApplyIfHealthy, foreground)
        }
    }

    private suspend fun clearSystemProxy() {
        val result = proxyController.clearProxy(_state.value.backendPreference)
        val priv = refreshPrivilegeStatus()
        if (!result.success && priv.isGlobalProxyActive) _state.update { it.copy(lastError = result.errorMessage) }
    }

    private suspend fun leaveLan(hostId: String) {
        link?.lifecycle?.onLanDeparture()
        stopGatewayLifecycleLoops()
        selfHeal.reset()
        _state.update { it.copy(
            selfHealPhase = selfHeal.phase, lastProbe = null, gatewaySseConnected = false,
            gatewayLifecycleState = GatewayLifecycleState.LEFT_REGISTERED_LAN, gatewayOfflineReason = null,
        ) }
        if (_state.value.userWantsProxyEnabled || _state.value.privilegeStatus.isGlobalProxyActive) clearSystemProxy()
        suspendRelay(hostId)
        requestTileUpdate()
    }

    private fun startProbe(lan: GatewayLink, host: GatewayHostProfile, force: Boolean, foreground: Boolean) {
        if (lan.probe?.isActive == true) return
        lan.probe = lan.scope.launch {
            val result = healthProber.probeTcp(host.sanitizedHost, host.httpProxyPort, network = lan.wifi.network)
            control.withLock {
                if (!current(lan) || lan.lifecycle.state.paused || lan.registration?.isActive == true) return@withLock
                val s = _state.value
                val action = selfHeal.recordProbe(result, host.autoHealEnabled, host.clampedFailureThreshold,
                    s.userWantsProxyEnabled, isOnTargetNetwork = true)
                _state.update { it.copy(selfHealPhase = selfHeal.phase, lastProbe = result) }
                if (action == SelfHealStateMachine.Action.PAUSE_PROXY) {
                    if (host.pairedIdentity != null) {
                        registrar.suspectBootstrap(lan.id)
                        hardPause(lan)
                    } else clearSystemProxy()
                    return@withLock
                }
                if (!result.reachable) return@withLock
                val priv = refreshPrivilegeStatus()
                val needsProxy = s.userWantsProxyEnabled && priv.isReady &&
                    (force || priv.currentGlobalHttpProxy != ProxySpec.fromProfile(host).getOrNull()?.globalHttpProxyValue)
                if (host.pairedIdentity == null) {
                    if (needsProxy) applyProxy(lan, host)
                    return@withLock
                }
                val heartbeat = CompanionHeartbeatPolicy.evaluate(
                    isOnWiFi = true, isHostReachable = true, hasPairedIdentity = true,
                    currentWifiIpv4 = lan.wifi.localIpv4, currentSsid = lan.wifi.ssid,
                    // A link has one address for life. Core may see another one, such as IPv6. That is no change.
                    lastReportedIpv4 = if (lan.verified) lan.wifi.localIpv4 else host.lastRegistration?.observedPeerIp,
                    lastReportedSsid = lan.wifi.ssid,
                    lastSyncAttemptUnixSecs = lan.lastAttemptSecs, lastRegistration = host.lastRegistration,
                    nowUnixSecs = System.currentTimeMillis() / 1000L, wifiJustReconnected = foreground,
                )
                if (needsProxy || heartbeat is CompanionHeartbeatTrigger.SyncNow) register(lan)
            }
        }
    }

    private suspend fun applyProxy(lan: GatewayLink, host: GatewayHostProfile) {
        val s = _state.value
        if (!current(lan) || !s.userWantsProxyEnabled || lan.lifecycle.state.paused) return
        if (host.pairedIdentity != null && lan.lifecycle.state != GatewayLifecycleState.CONNECTED) return
        val spec = ProxySpec.fromProfile(host).getOrNull() ?: return
        val result = proxyController.applyProxy(spec, s.backendPreference)
        if (!result.success) _state.update { it.copy(lastError = result.errorMessage) }
        refreshPrivilegeStatus()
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
        // Only a gateway on the current LAN link may be contacted. Elsewhere the Mac keeps the
        // pairing until the user removes the device there.
        val lan = link?.takeIf { it.id == hostId && current(it) }
        if (_state.value.activeHost?.id == hostId) {
            stopGatewayLifecycleLoops()
        }
        val doomed = _state.value.hosts.firstOrNull { it.id == hostId }
        doomed?.pairedIdentity?.let { endPairing(it, doomed, lan?.rpc) }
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
        scope.launch {
            // Only now: a registration that is just finishing stores its token as long as the entry exists.
            registrar.forget(hostId)
            refreshEnvironmentAndProbe()
        }
    }

    /**
     * Forgets the key of a pairing that this phone gives up and tells the Mac at [host] to end it,
     * if [rpc] may contact it. Best effort: an older Core refuses, and then the entry stays on the
     * Mac until the user removes it there.
     */
    private fun endPairing(
        identity: PairedCompanionIdentity,
        host: GatewayHostProfile,
        rpc: KirikaRpcClient?,
    ): Job = scope.launch {
        val privateKey = vault.readBytes(identity.vaultPrivateKeyId)
        vault.delete(identity.vaultPrivateKeyId)
        // Another Mac can have taken over the address. It does not know this pairing.
        if (rpc == null || privateKey == null || !host.webUiUsesHttps ||
            host.pairedIdentity?.coreInstanceIdHex != identity.coreInstanceIdHex
        ) return@launch
        val origin = host.webUiBaseUrl ?: return@launch
        val pin = normalizeGatewayPin(host.gatewayCertFingerprint) ?: return@launch
        try {
            withTimeoutOrNull(END_PAIRING_TIMEOUT_MS) {
                rpc.revokeOwnPairing(origin, pin, identity, privateKey)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // The phone has given up the pairing either way.
        }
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

                            val existing = _state.value.hosts.entryFor(fragment.coreInstanceIdHex, hostAddr)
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

                            val pairingWifi = healthProber.inspectWifiEnvironment()
                            val updated = base.copy(
                                registeredLanCidr = LanMembershipPolicy.subnet(pairingWifi.localIpv4, pairingWifi.prefixLength),
                                lastRegistration = null,
                                hostAddress = hostAddr,
                                webUiPort = webPort,
                                webUiUsesHttps = isHttps,
                                gatewayCertFingerprint = nonZeroFp ?: base.gatewayCertFingerprint,
                                targetSsids = ssidResolution.resolvedSsids,
                                pairedIdentity = identity,
                            )
                            stopGatewayLifecycleLoops()
                            upsertHost(updated, probeAfter = false)
                            registrar.forget(updated.id)
                            // End the old pairing before the first registration of the new one. Until
                            // then the Mac lists this phone twice and may refuse the new registration,
                            // because the old pairing still holds the phone's address.
                            val replaced = base.pairedIdentity?.let {
                                endPairing(it, updated, pairingWifi.network?.let(rpcClient::onNetwork) ?: rpcClient)
                            }
                            replacedPairing = replaced
                            _state.update {
                                it.withProxyOnAfterPairing().copy(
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
                            // Not running yet after a first pairing or a revocation.
                            if (_state.value.userWantsProxyEnabled && !isMonitorServiceActive) startMonitorService()
                            onCompleted()
                            if (ssidResolution.source == HomeSsidResolutionSource.ACTIVE_CONNECTED_WIFI) {
                                showToast(
                                    "${_state.value.t(L10nKey.PAIR_APPROVED_TOAST)} · ${ssidResolution.autoSelectedSsid}",
                                )
                            } else {
                                showToast(_state.value.t(L10nKey.PAIR_APPROVED_TOAST))
                            }
                            replaced?.join()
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

    suspend fun syncCompanionRegistration(silent: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val task = control.withLock {
            val lan = link ?: return@withLock null
            if (!current(lan) || lan.key.identity == null || lan.lifecycle.state == GatewayLifecycleState.SOFT_STANDBY) {
                return@withLock null
            }
            register(lan, silent)
        } ?: return@withContext false
        try {
            task.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    /**
     * Single flight per link, and [CompanionRegistrar] spaces out the links. A late response cannot
     * change the proxy on another network. A relay token in it is still kept for the next registration.
     */
    private fun register(lan: GatewayLink, silent: Boolean = true): Deferred<Boolean>? {
        lan.registration?.takeIf { it.isActive }?.let { return it }
        if (!current(lan) || lan.lifecycle.state == GatewayLifecycleState.SOFT_STANDBY ||
            System.currentTimeMillis() < lan.retryAtMs
        ) return null
        val host = _state.value.activeHost ?: return null
        val origin = host.webUiBaseUrl ?: return null
        val pin = normalizeGatewayPin(host.gatewayCertFingerprint) ?: return null
        val identity = host.pairedIdentity
        if (!host.webUiUsesHttps || identity == null) return null
        lan.standbyHealthJob?.cancel()
        lan.standbyHealthJob = null
        lan.lastAttemptSecs = System.currentTimeMillis() / 1000L
        _state.update { it.copy(isSyncingDevice = true) }
        return lan.scope.async {
            val registrationJob = currentCoroutineContext()[Job]
            try {
                val device = collectDeviceMetadata()
                val request = SelfRegisterCompanionDeviceRequestDto(
                    deviceName = device.deviceName, deviceModel = device.deviceModel, osVersion = device.osVersion,
                    appVersion = BuildConfig.VERSION_NAME, currentSsid = lan.wifi.ssid.orEmpty(),
                    reportedLanIpv4 = lan.wifi.localIpv4, wantsDhcpRegistration = true,
                    deviceKind = device.deviceKind, modelIdentifier = device.modelIdentifier, osName = device.osName,
                    cpuArch = device.cpuArch, chipName = device.chipName,
                )
                val registration = registrar.register(lan.id, identity.clientId, object : RegistrationLink {
                    override suspend fun session() = sessionFor(lan)
                    override fun dropSession() {
                        lan.session = null
                    }
                    override suspend fun send(session: ActiveKirikaSession, requestRelayBootstrap: Boolean) =
                        lan.rpc.selfRegisterCompanionDevice(
                            origin, pin, session, request.copy(requestRelayBootstrap = requestRelayBootstrap),
                        )
                    override fun stillPaired() =
                        _state.value.hosts.any { it.id == lan.id && it.pairedIdentity == identity }
                })
                val response = registration.response
                if (response.registeredInDevices == false ||
                    (response.registeredInDevices == null && response.deviceId.isNullOrBlank() && response.relayBootstrap == null)
                ) {
                    throw KirikaRpcException.MalformedResponse("Gateway declined device registration")
                }
                val live = healthProber.inspectWifiEnvironment()
                val wifi = live.copy(ssid = resolveCurrentSsid(live, _state.value.privilegeStatus))
                control.withLock {
                    currentCoroutineContext().ensureActive()
                    if (!current(lan)) return@withLock false
                    val latest = _state.value.activeHost ?: return@withLock false
                    if (wifi != lan.wifi || live != healthProber.inspectWifiEnvironment() ||
                        wifi.membership(latest, true) != LanMembership.IN_REGISTERED_LAN
                    ) {
                        scope.launch { refreshEnvironmentAndProbe() }
                        return@withLock false
                    }
                    val boot = response.relayBootstrap
                    val updated = latest.copy(
                        registeredLanCidr = LanMembershipPolicy.subnet(wifi.localIpv4, wifi.prefixLength),
                        lastRegistration = registration.snapshot,
                        httpProxyPort = boot?.validHttpProxyPort ?: latest.httpProxyPort,
                        excludedDomains = boot?.excludedDomains?.takeIf { it.isNotEmpty() } ?: latest.excludedDomains,
                    )
                    upsertHost(updated, probeAfter = false)
                    lan.verified = true
                    lan.lifecycle.onRegistered()
                    if (response.eventsPath != null) lan.sseUnsupported = false
                    publishLifecycle(lan)
                    if (_state.value.userWantsProxyEnabled && _state.value.privilegeStatus.isReady &&
                        registration.mustReloadTransport(
                            activeProxy = _state.value.privilegeStatus.currentGlobalHttpProxy,
                            wantedProxy = ProxySpec.fromProfile(updated).getOrNull()?.globalHttpProxyValue,
                        )
                    ) applyProxy(lan, updated)
                    if (!silent) showToast(_state.value.let { it.t(it.syncMessageKey) })
                    ensureGatewaySseSubscribed(lan)
                    true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (error: Exception) {
                control.withLock {
                    currentCoroutineContext().ensureActive()
                    if (current(lan)) {
                        if (!silent) _state.update { it.copy(lastError = error.message ?: error.javaClass.simpleName) }
                        if (error is KirikaRpcException.RateLimited) {
                            lan.retryAtMs = System.currentTimeMillis() +
                                CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(error.retryAfterSeconds)
                        }
                        if (error.isIdentityFailure() || (!lan.verified && error is java.io.IOException &&
                                (lan.wifi.ssid == null || host.normalizedSsids.isEmpty()))
                        ) rejectLink(lan) else hardPause(lan)
                    }
                }
                false
            } finally {
                withContext(NonCancellable) {
                    control.withLock {
                        if (link === lan && lan.registration === registrationJob) {
                            lan.registration = null
                            _state.update { it.copy(isSyncingDevice = false) }
                        }
                    }
                }
            }
        }.also { lan.registration = it }
    }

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

    private suspend fun sessionFor(lan: GatewayLink): ActiveKirikaSession = lan.auth.withLock {
        val existing = lan.session
        if (existing != null && System.currentTimeMillis() / 1000L + existing.clockOffsetSecs < existing.expiresUnixSecs - 15L) {
            return@withLock existing
        }
        val identity = checkNotNull(lan.key.identity)
        val privateKey = checkNotNull(vault.readBytes(identity.vaultPrivateKeyId))
        lan.rpc.performHandshake(
            hostOrigin = checkNotNull(lan.key.origin),
            pinnedFp = checkNotNull(normalizeGatewayPin(lan.key.pin)),
            identity = identity,
            privateKeyRaw32 = privateKey,
        ).also { lan.session = it }
    }

    /** Core has withdrawn the relay token of [hostId], or no longer accepts this phone. */
    private fun clearCachedRelayCredentialsForHost(hostId: String) {
        registrar.forget(hostId)
        suspendRelay(hostId)
    }

    /**
     * Stops treating the relay as available. The token stays in the vault: losing a network does not
     * end it, and replacing it would cut whatever Core still serves with it.
     */
    private fun suspendRelay(hostId: String) {
        _state.update { current ->
            current.copy(hosts = current.hosts.map { host ->
                if (host.id == hostId && host.lastRegistration != null) {
                    host.copy(lastRegistration = host.lastRegistration.withoutCachedRelayCredentials())
                } else host
            })
        }
        persistCurrentState()
    }

    private fun current(lan: GatewayLink): Boolean {
        val host = _state.value.activeHost ?: return false
        return link === lan && !isPairingTrafficPaused && host.id == lan.id &&
            host.pairedIdentity == lan.key.identity && host.webUiBaseUrl == lan.key.origin &&
            host.gatewayCertFingerprint == lan.key.pin
    }

    private fun stopGatewayLifecycleLoops() {
        val old = link
        link = null
        old?.scope?.cancel()
        browser.stop()
        _state.update { it.copy(gatewaySseConnected = false, isSyncingDevice = false) }
    }

    private fun publishLifecycle(lan: GatewayLink) {
        _state.update { it.copy(
            gatewayLifecycleState = lan.lifecycle.state, gatewayOfflineReason = lan.lifecycle.lastOfflineReason,
        ) }
        requestTileUpdate()
    }

    private fun Throwable.isIdentityFailure(): Boolean =
        this is javax.net.ssl.SSLException || this is KirikaRpcException.CryptoMismatch ||
            this is KirikaRpcException.Unauthorized || this is KirikaRpcException.MalformedResponse

    private suspend fun rejectLink(lan: GatewayLink) {
        rejectedLink = lan.key
        // Cancelling this link must not interrupt clearing the global proxy.
        withContext(NonCancellable) { leaveLan(lan.id) }
    }

    private fun startBrowser(lan: GatewayLink) {
        val names = _state.value.hosts.mapNotNull { host ->
            if (host.pairedIdentity != null && host.webUiUsesHttps &&
                lan.wifi.membership(host, null) !is LanMembership.LEFT_REGISTERED_LAN
            ) GatewayWakeupMatcher(host.gatewayCertFingerprint).instanceName else null
        }.toSet()
        if (names.isEmpty() || !current(lan)) return
        val matcher = GatewayWakeupMatcher(lan.key.pin)
        browser.start(checkNotNull(lan.wifi.network), names) { instance, hint ->
            // Discovery is passive for inactive profiles. Never change the user's selected host.
            if (lan.key.identity == null || instance != matcher.instanceName) return@start
            lan.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                control.withLock {
                    if (!current(lan)) return@withLock
                    val connected = _state.value.gatewaySseConnected
                    val action = if (hint == null) matcher.lost(instance, connected)
                        else matcher.update(instance, hint, lan.lifecycle.state.paused || !lan.verified, connected)
                    when (action) {
                        WakeupAction.PAUSE -> if (!lan.lifecycle.state.paused || lan.registration?.isActive == true) {
                            hardPause(lan)
                        }
                        WakeupAction.VERIFY -> {
                            if (lan.registration?.isActive != true && lan.lifecycle.state != GatewayLifecycleState.SOFT_STANDBY) {
                                lan.session = null
                                register(lan)
                            }
                        }
                        WakeupAction.IGNORE -> Unit
                    }
                }
            }
        }
    }

    private fun ensureGatewaySseSubscribed(lan: GatewayLink) {
        if (!current(lan) || lan.sseUnsupported || lan.sseJob?.isActive == true) return
        val host = _state.value.activeHost ?: return
        val origin = host.webUiBaseUrl ?: return
        val pin = normalizeGatewayPin(host.gatewayCertFingerprint) ?: return
        lan.sseJob = lan.scope.launch {
            val stream = currentCoroutineContext()[Job]
            var refreshed = false
            while (isActive) {
                val result = try {
                    lan.rpc.streamCompanionEvents(
                        hostOrigin = origin, pinnedFp = pin, session = sessionFor(lan),
                        eventsPath = host.lastRegistration?.effectiveEventsPath ?: DEFAULT_COMPANION_EVENTS_PATH,
                        onConnected = {
                            control.withLock {
                                if (current(lan) && lan.sseJob === stream) {
                                    refreshed = false
                                    lan.lifecycle.onSseConnected()
                                    _state.update { it.copy(gatewaySseConnected = true) }
                                    publishLifecycle(lan)
                                }
                            }
                        },
                        onEvent = { event ->
                            // Finish each local transition before reading the next frame, including
                            // the immediate offline status that follows a keep_stream announcement.
                            control.withLock {
                                if (current(lan) && lan.sseJob === stream) {
                                    withContext(NonCancellable) {
                                        if (event is CompanionGatewaySseEvent.Status) noteGeneration(lan, event.generation)
                                        val actions = lan.lifecycle.onSseEvent(event, _state.value.userWantsProxyEnabled, true)
                                        executeLifecycleActions(lan, actions)
                                    }
                                }
                            }
                        },
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Exception) {
                    if (error.isIdentityFailure()) {
                        control.withLock { if (current(lan) && lan.sseJob === stream) rejectLink(lan) }
                        return@launch
                    }
                    CompanionSseStreamResult.Ended
                }
                val wait = control.withLock {
                    if (!current(lan) || lan.sseJob !== stream) return@launch
                    _state.update { it.copy(gatewaySseConnected = false) }
                    when {
                        lan.lifecycle.state == GatewayLifecycleState.SOFT_STANDBY -> {
                            hardPause(lan)
                            return@launch
                        }
                        result is CompanionSseStreamResult.Unauthorized -> {
                            clearCachedRelayCredentialsForHost(lan.id)
                            if (refreshed) {
                                rejectLink(lan)
                                return@launch
                            }
                            refreshed = true
                            lan.session = null
                            CompanionRateLimitPolicy.authRetryDelayMs(result.retryAfterSeconds)
                        }
                        result is CompanionSseStreamResult.RateLimited ->
                            CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(result.retryAfterSeconds)
                        result == CompanionSseStreamResult.Unimplemented -> {
                            lan.sseUnsupported = true
                            return@launch
                        }
                        else -> {
                            hardPause(lan)
                            return@launch
                        }
                    }
                }
                delay(wait)
            }
        }
    }

    /** A token from before a configuration change is dead. The next heartbeat gets a new one. */
    private fun noteGeneration(lan: GatewayLink, generation: Long) {
        if (registrar.observeGeneration(lan.id, lan.generation, generation)) suspendRelay(lan.id)
        lan.generation = generation
    }

    private suspend fun hardPause(lan: GatewayLink) = withContext(NonCancellable) {
        executeLifecycleActions(lan, lan.lifecycle.onResumeRefreshFailed())
    }

    private suspend fun executeLifecycleActions(lan: GatewayLink, actions: List<GatewayLifecycleAction>) {
        publishLifecycle(lan)
        for (action in actions) {
            when (action) {
                GatewayLifecycleAction.ClearSystemProxy -> {
                    lan.probe?.cancel()
                    lan.standbyHealthJob?.cancel()
                    selfHeal.reset()
                    _state.update { it.copy(selfHealPhase = selfHeal.phase, lastProbe = null) }
                    clearSystemProxy()
                }
                GatewayLifecycleAction.ClearCachedRelayState -> {
                    lan.registration?.cancel()
                    clearCachedRelayCredentialsForHost(lan.id)
                }
                GatewayLifecycleAction.SuspendCachedRelayState -> {
                    lan.registration?.cancel()
                    suspendRelay(lan.id)
                }
                GatewayLifecycleAction.DeletePairingCredentials -> {
                    stopGatewayLifecycleLoops()
                    lan.key.identity?.let { vault.delete(it.vaultPrivateKeyId) }
                    _state.update { it.withPairingRevoked(lan.id) }
                    registrar.forget(lan.id)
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
                    lan.sseJob?.cancel()
                    lan.sseJob = null
                    lan.session = null
                    _state.update { it.copy(gatewaySseConnected = false) }
                    startStandbyHealthPolling(lan, action.graceMs)
                }
                is GatewayLifecycleAction.RefreshRegistrationAndResume -> {
                    // register() rechecks current user intent before writing the proxy.
                    register(lan)
                }
            }
        }
    }

    /** NSD is primary. Never probe a soft-paused stream, even on a heartbeat or app resume. */
    private fun startStandbyHealthPolling(lan: GatewayLink, graceMs: Long) {
        val origin = lan.key.origin ?: return
        val pin = normalizeGatewayPin(lan.key.pin) ?: return
        val firstDelay = lan.lifecycle.state.fallbackDelayMs(graceMs) ?: return
        lan.standbyHealthJob = lan.scope.launch {
            var waitMs = firstDelay
            while (isActive) {
                delay(waitMs)
                waitMs = GatewayLifecycleState.STANDBY_PAUSED.fallbackDelayMs() ?: return@launch
                val result = try {
                    lan.rpc.probeGatewayHealth(origin, pin, sessionFor(lan))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (error: Exception) {
                    if (error.isIdentityFailure()) {
                        control.withLock { if (current(lan)) rejectLink(lan) }
                        return@launch
                    }
                    if (error is KirikaRpcException.RateLimited) {
                        waitMs = maxOf(waitMs, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(error.retryAfterSeconds))
                    }
                    continue
                }
                control.withLock {
                    currentCoroutineContext().ensureActive()
                    if (!current(lan) || lan.lifecycle.state != GatewayLifecycleState.STANDBY_PAUSED) return@launch
                    when (result) {
                        is GatewayHealthProbeOutcome.Online -> if (result.status.relayAvailable != false) {
                            result.status.generation?.let { noteGeneration(lan, it) }
                            val actions = lan.lifecycle.onHealthProbeResult(
                                result.status, _state.value.userWantsProxyEnabled, isOnHomeWifi = true,
                            )
                            executeLifecycleActions(lan, actions)
                        }
                        is GatewayHealthProbeOutcome.Unauthorized -> {
                            lan.session = null
                            clearCachedRelayCredentialsForHost(lan.id)
                        }
                        is GatewayHealthProbeOutcome.RateLimited ->
                            waitMs = maxOf(waitMs, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(result.retryAfterSeconds))
                        GatewayHealthProbeOutcome.Unimplemented -> register(lan)
                        is GatewayHealthProbeOutcome.Offline -> Unit
                    }
                }
            }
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

    private companion object {
        /** The new pairing waits this long at most for the Mac to end the old one. */
        const val END_PAIRING_TIMEOUT_MS = 10_000L
    }
}
