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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import network.shirabe.linker.BuildConfig
import network.shirabe.linker.core.AppIconVariant
import network.shirabe.linker.core.CompanionHeartbeatPolicy
import network.shirabe.linker.core.CompanionHeartbeatTrigger
import network.shirabe.linker.core.CompanionLocale
import network.shirabe.linker.core.CompanionQRPayload
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.HealthProbeSnapshot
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
import network.shirabe.linker.data.AppPreferencesStore
import network.shirabe.linker.data.PersistedAppConfig
import network.shirabe.linker.data.SecureVault
import network.shirabe.linker.net.ActiveKirikaSession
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
    val lastProbe: HealthProbeSnapshot? = null,
    val isBusy: Boolean = false,
    val isSyncingDevice: Boolean = false,
    val isStartingPairing: Boolean = false,
    val pendingPairingSas: String? = null,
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
    private val selfHeal = SelfHealStateMachine()
    private val activeSessions = ConcurrentHashMap<String, ActiveKirikaSession>()
    private val lastReportedIpv4ByHost = ConcurrentHashMap<String, String>()
    private val lastReportedSsidByHost = ConcurrentHashMap<String, String>()
    private val lastSyncAttemptByHost = ConcurrentHashMap<String, Long>()
    private val lastSyncedReconnectGenByHost = ConcurrentHashMap<String, Long>()
    private val wifiReconnectGeneration = AtomicLong(0L)
    private val hasInspectedWifiOnce = AtomicBoolean(false)
    private val monitorServiceRunning = AtomicBoolean(false)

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
                selfHeal.reset()
                _state.update { it.copy(selfHealPhase = selfHeal.phase, lastProbe = null) }
                requestTileUpdate()
                return@withLock
            }

            val onTargetWifi = wifi.isOnWifi && host.matchesWifiSsid(resolvedSsid)
            if (!onTargetWifi) {
                val departAction = selfHeal.recordNetworkDeparted(proxyCurrentlyApplied = priv.isGlobalProxyActive)
                if (departAction == SelfHealStateMachine.Action.PAUSE_PROXY && priv.isReady) {
                    proxyController.clearProxy(currentState.backendPreference)
                }
                val updatedPriv = proxyController.inspectStatus(currentState.backendPreference)
                _state.update {
                    it.copy(
                        privilegeStatus = updatedPriv,
                        selfHealPhase = selfHeal.phase,
                        lastProbe = selfHeal.lastProbe,
                    )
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
        selfHeal.reset()
        _state.update {
            it.copy(
                activeHostId = hostId,
                selfHealPhase = selfHeal.phase,
                lastProbe = null,
            )
        }
        persistCurrentState()
        scope.launch { refreshEnvironmentAndProbe() }
    }

    fun deleteHost(hostId: String) {
        val doomed = _state.value.hosts.firstOrNull { it.id == hostId }
        if (doomed != null) {
            vault.delete("relay-token-${doomed.id}")
            doomed.pairedIdentity?.vaultPrivateKeyId?.let { vault.delete(it) }
        }
        activeSessions.remove(hostId)
        lastReportedIpv4ByHost.remove(hostId)
        lastReportedSsidByHost.remove(hostId)
        lastSyncAttemptByHost.remove(hostId)
        lastSyncedReconnectGenByHost.remove(hostId)
        _state.update { current ->
            val remaining = current.hosts.filterNot { it.id == hostId }
            val nextActive = if (current.activeHostId == hostId) remaining.firstOrNull()?.id else current.activeHostId
            current.copy(hosts = remaining, activeHostId = nextActive)
        }
        persistCurrentState()
        requestTileUpdate()
    }

    fun openQrDialog() {
        _state.update { it.copy(showQrPairingDialog = true) }
    }

    fun closeQrDialog() {
        _state.update { it.copy(showQrPairingDialog = false) }
    }

    fun handleIncomingDeepLink(raw: String) {
        val parsed = CompanionQRPayload.parse(raw)
        if (parsed == null) {
            _state.update { it.copy(lastError = it.t(L10nKey.QR_INVALID_ERROR)) }
            return
        }
        when (parsed.sourceKind) {
            is CompanionQRPayload.SourceKind.ShirabePairingLink -> {
                _state.update { it.copy(showQrPairingDialog = true, lastError = null) }
                startNativePairing(raw) {
                    _state.update { it.copy(showQrPairingDialog = false) }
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

        val ssids = base.targetSsids.toMutableList()
        val suggested = parsed.suggestedSsid
        if (!suggested.isNullOrBlank() && !ssids.contains(suggested)) {
            ssids.add(suggested)
        }

        val updated = base.copy(
            hostAddress = parsed.hostAddress,
            webUiPort = parsed.webUiPort,
            webUiUsesHttps = parsed.webUiUsesHttps,
            httpProxyPort = parsed.httpProxyPort ?: base.httpProxyPort,
            gatewayCertFingerprint = parsed.gatewayCertFingerprint ?: base.gatewayCertFingerprint,
            targetSsids = ssids,
        )
        upsertHost(updated, bearerToken = parsed.bearerToken, probeAfter = true)
        _state.update { current ->
            current.copy(
                activeHostId = updated.id,
                pendingSsidPickerHostId = if (updated.normalizedSsids.isEmpty()) updated.id else current.pendingSsidPickerHostId,
            )
        }
        persistCurrentState()
        showToast(_state.value.t(L10nKey.QR_IMPORTED_TOAST))
        if (updated.normalizedSsids.isEmpty()) {
            scope.launch { discoverWifiNetworks(triggerActiveScan = false) }
        }
        return Result.success(updated)
    }

    // MARK: - Wi-Fi SSID Discovery & Intermediate Picker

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
        pairingJob?.cancel()
        pairingJob = null
        _state.update { it.copy(isStartingPairing = false, pendingPairingSas = null) }
    }

    fun startNativePairing(rawUrl: String, onCompleted: () -> Unit) {
        cancelPendingPairing()
        _state.update { it.copy(isStartingPairing = true, lastError = null) }

        pairingJob = scope.launch {
            try {
                val fragment = ParsedKirikaPairingFragment.parse(rawUrl)
                val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
                val pending = rpcClient.beginPairing(
                    fragment = fragment,
                    displayName = "$deviceLabel (Shirabe Linker Android)",
                )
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
                            _state.update {
                                it.copy(
                                    isStartingPairing = false,
                                    pendingPairingSas = null,
                                    lastError = it.t(L10nKey.PAIR_REJECTED_ERROR),
                                )
                            }
                            return@launch
                        }
                        is PairingPollStatus.Approved -> {
                            _state.update { it.copy(isStartingPairing = false, pendingPairingSas = null) }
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

                            val ssids = base.targetSsids.toMutableList()
                            val suggested = fragment.suggestedSsid
                            if (!suggested.isNullOrBlank() && !ssids.contains(suggested)) {
                                ssids.add(suggested)
                            }

                            val updated = base.copy(
                                hostAddress = hostAddr,
                                webUiPort = webPort,
                                webUiUsesHttps = isHttps,
                                gatewayCertFingerprint = nonZeroFp ?: base.gatewayCertFingerprint,
                                targetSsids = ssids,
                                pairedIdentity = identity,
                            )
                            upsertHost(updated, probeAfter = false)
                            _state.update { it.copy(activeHostId = updated.id) }
                            persistCurrentState()
                            showToast(_state.value.t(L10nKey.PAIR_APPROVED_TOAST))
                            syncCompanionRegistration(silent = true)
                            refreshEnvironmentAndProbe()
                            onCompleted()
                            val latestHost = _state.value.hosts.firstOrNull { it.id == updated.id } ?: updated
                            if (latestHost.normalizedSsids.isEmpty()) {
                                _state.update { it.copy(pendingSsidPickerHostId = latestHost.id) }
                                discoverWifiNetworks(triggerActiveScan = false)
                            }
                            return@launch
                        }
                    }
                }
                _state.update {
                    it.copy(
                        isStartingPairing = false,
                        pendingPairingSas = null,
                        lastError = "Pairing approval timed out after 120 seconds.",
                    )
                }
            } catch (ce: CancellationException) {
                _state.update { it.copy(isStartingPairing = false, pendingPairingSas = null) }
                throw ce
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        isStartingPairing = false,
                        pendingPairingSas = null,
                        lastError = e.message ?: e.javaClass.simpleName,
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
    ) = withContext(Dispatchers.IO) {
        if (silent) {
            if (!syncMutex.tryLock()) return@withContext
        } else {
            syncMutex.lock()
        }

        var syncedHostId: String? = null
        try {
            val current = _state.value
            val host = current.activeHost ?: return@withContext
            if (expectedHostId != null && host.id != expectedHostId) return@withContext
            val origin = host.webUiBaseUrl ?: return@withContext
            val identity = host.pairedIdentity ?: return@withContext
            val privKeyRaw = vault.readBytes(identity.vaultPrivateKeyId) ?: return@withContext

            syncedHostId = host.id
            _state.update { it.copy(isSyncingDevice = true) }

            val nowSecs = System.currentTimeMillis() / 1000L
            lastSyncAttemptByHost[host.id] = nowSecs

            val existing = activeSessions[host.id]
            val pinnedFp = host.gatewayCertFingerprint.ifEmpty { null }
            val session = if (existing != null &&
                nowSecs + existing.clockOffsetSecs < existing.expiresUnixSecs - 15L
            ) {
                existing
            } else {
                rpcClient.performHandshake(
                    hostOrigin = origin,
                    pinnedFp = pinnedFp,
                    identity = identity,
                    privateKeyRaw32 = privKeyRaw,
                ).also { activeSessions[host.id] = it }
            }

            val wifi = healthProber.inspectWifiEnvironment()
            val resolvedSsid = resolveCurrentSsid(wifi, _state.value.privilegeStatus)
                ?: observedSsid?.trim()?.takeIf { it.isNotEmpty() }
            val reportedIpv4 = if (wifi.isOnWifi) {
                wifi.localIpv4.ifEmpty { observedWifiIpv4?.trim().orEmpty() }
            } else {
                ""
            }
            val syncedReconnectGen = wifiReconnectGeneration.get()
            val req = SelfRegisterCompanionDeviceRequestDto(
                deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                deviceModel = Build.MODEL.orEmpty(),
                osVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                appVersion = BuildConfig.VERSION_NAME,
                currentSsid = resolvedSsid.orEmpty(),
                reportedLanIpv4 = reportedIpv4,
                wantsDhcpRegistration = true,
                requestRelayBootstrap = true,
            )

            val resp = rpcClient.selfRegisterCompanionDevice(
                hostOrigin = origin,
                pinnedFp = pinnedFp,
                session = session,
                request = req,
            )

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
            upsertHost(updatedHost, bearerToken = boot?.relayBearerToken, probeAfter = false)
            if (!silent) {
                showToast(_state.value.t(L10nKey.DEVICE_SYNC_PAIRED))
            }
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
        } catch (e: Exception) {
            syncedHostId?.let { activeSessions.remove(it) }
            if (!silent) {
                _state.update { it.copy(lastError = e.message ?: e.javaClass.simpleName) }
            }
        } finally {
            _state.update { it.copy(isSyncingDevice = false) }
            syncMutex.unlock()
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
