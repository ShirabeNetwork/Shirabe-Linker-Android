package network.shirabe.linker

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.security.KeyChain
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import network.shirabe.linker.core.GatewayHostProfile
import network.shirabe.linker.core.L10nKey
import network.shirabe.linker.service.GatewayCoordinator
import network.shirabe.linker.service.GatewayHealthProber
import network.shirabe.linker.ui.CaInstallGuideDialog
import network.shirabe.linker.ui.GatewayScreen
import network.shirabe.linker.ui.HostEditorDialog
import network.shirabe.linker.ui.HostsScreen
import network.shirabe.linker.ui.QrScannerDialog
import network.shirabe.linker.ui.SettingsScreen
import network.shirabe.linker.ui.WifiSsidPickerDialog
import network.shirabe.linker.ui.toColor

class MainActivity : ComponentActivity() {
    private val coordinator: GatewayCoordinator
        get() = (application as ShirabeLinkerApp).coordinator

    private var foregroundHeartbeatJob: Job? = null
    private var foregroundWifiCallback: ConnectivityManager.NetworkCallback? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* Ongoing notification simply appears once granted */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
        }

        setContent {
            ShirabeLinkerRoot(
                coordinator = coordinator,
                onApplyWindowColors = { bgArgb, navArgb, isDark ->
                    @Suppress("DEPRECATION")
                    window.statusBarColor = bgArgb
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = navArgb
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !isDark
                        isAppearanceLightNavigationBars = !isDark
                    }
                },
                onRequestNotificationPermission = ::requestNotificationPermissionIfNeeded,
                onCopyToClipboard = ::copyToClipboard,
                onOpenWebUi = ::openWebUiUrl,
                onLaunchCaInstall = ::saveAndInstallCaCertificate,
                onOpenSecuritySettings = ::openSecuritySettings,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        lifecycleScope.launch(Dispatchers.IO) {
            coordinator.handleAppForegroundResume()
        }
        registerForegroundWifiCallback()
        startForegroundHeartbeatLoop()
    }

    override fun onPause() {
        unregisterForegroundWifiCallback()
        foregroundHeartbeatJob?.cancel()
        foregroundHeartbeatJob = null
        super.onPause()
    }

    private fun registerForegroundWifiCallback() {
        if (foregroundWifiCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (coordinator.isMonitorServiceActive) return
                lifecycleScope.launch(Dispatchers.IO) {
                    coordinator.handleWifiReconnected()
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (coordinator.isMonitorServiceActive) return
                val liveIpv4 = GatewayHealthProber.extractWifiIpv4(linkProperties)
                lifecycleScope.launch(Dispatchers.IO) {
                    coordinator.handleWifiLinkPropertiesChanged(liveIpv4.ifEmpty { null })
                }
            }

            override fun onLost(network: Network) {
                if (coordinator.isMonitorServiceActive) return
                lifecycleScope.launch(Dispatchers.IO) {
                    coordinator.handleWifiLostOrChanged()
                }
            }
        }
        runCatching {
            cm.registerNetworkCallback(request, cb)
            foregroundWifiCallback = cb
        }
    }

    private fun unregisterForegroundWifiCallback() {
        val cb = foregroundWifiCallback ?: return
        foregroundWifiCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun startForegroundHeartbeatLoop() {
        foregroundHeartbeatJob?.cancel()
        foregroundHeartbeatJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(FOREGROUND_HEARTBEAT_INTERVAL_MS)
                if (!coordinator.isMonitorServiceActive && coordinator.state.value.activeHost != null) {
                    coordinator.refreshEnvironmentAndProbe()
                }
            }
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val data = intent?.dataString ?: return
        if (data.startsWith("shirabe-linker://", ignoreCase = true) ||
            data.startsWith("shirabe-companion://", ignoreCase = true)
        ) {
            coordinator.handleIncomingDeepLink(data)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Shirabe Linker", text))
        coordinator.showToast(coordinator.state.value.t(L10nKey.COPIED_TOAST))
    }

    private fun openWebUiUrl(rawUrl: String) {
        val uri = Uri.parse(rawUrl)
        val palette = coordinator.state.value.palette
        val launchedCustomTab = runCatching {
            val builder = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
            @Suppress("DEPRECATION")
            builder.setToolbarColor(palette.windowBg.toColor().toArgb())
            builder.build().launchUrl(this, uri)
        }.isSuccess

        if (!launchedCustomTab) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }
        }
    }

    private suspend fun saveAndInstallCaCertificate(certBytes: ByteArray): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                // Save a copy in Downloads so Android 11+ Settings -> Install a certificate can select it easily.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, "shirabe-gateway-ca.crt")
                        put(MediaStore.Downloads.MIME_TYPE, "application/x-x509-ca-cert")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(certBytes) }
                    }
                }
                withContext(Dispatchers.Main) {
                    val installIntent = KeyChain.createInstallIntent().apply {
                        putExtra(KeyChain.EXTRA_NAME, "Shirabe Gateway CA")
                        putExtra(KeyChain.EXTRA_CERTIFICATE, certBytes)
                    }
                    startActivity(installIntent)
                }
            }
        }

    private fun openSecuritySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    companion object {
        private const val FOREGROUND_HEARTBEAT_INTERVAL_MS = 15_000L
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ShirabeLinkerRoot(
    coordinator: GatewayCoordinator,
    onApplyWindowColors: (bgArgb: Int, navArgb: Int, isDark: Boolean) -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onCopyToClipboard: (String) -> Unit,
    onOpenWebUi: (String) -> Unit,
    onLaunchCaInstall: suspend (ByteArray) -> Result<Unit>,
    onOpenSecuritySettings: () -> Unit,
) {
    val state by coordinator.state.collectAsStateWithLifecycle()
    val p = state.palette
    val uiScope = rememberCoroutineScope()

    var selectedTab by remember { mutableIntStateOf(0) }
    var editingHost by remember { mutableStateOf<Pair<Boolean, GatewayHostProfile?>>(false to null) }
    var showCaDialog by remember { mutableStateOf(false) }
    var caDownloading by remember { mutableStateOf(false) }
    var caError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.themeScheme) {
        onApplyWindowColors(
            p.windowBg.toColor().toArgb(),
            p.railBg.toColor().toArgb(),
            p.isDark,
        )
    }

    val topTitle = when (selectedTab) {
        0 -> state.t(L10nKey.APP_TITLE)
        1 -> state.t(L10nKey.TAB_HOSTS)
        else -> state.t(L10nKey.TAB_SETTINGS)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = p.windowBg.toColor(),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = topTitle,
                            color = p.textPrimary.toColor(),
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    actions = {
                        IconButton(onClick = { coordinator.openQrDialog() }) {
                            Icon(
                                imageVector = Icons.Rounded.QrCodeScanner,
                                contentDescription = state.t(L10nKey.SCAN_QR),
                                tint = p.accent.toColor(),
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = p.windowBg.toColor(),
                    ),
                )
            },
            bottomBar = {
                NavigationBar(
                    containerColor = p.railBg.toColor(),
                    tonalElevation = 0.dp,
                ) {
                    val navColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = p.accent.toColor(),
                        selectedTextColor = p.accent.toColor(),
                        indicatorColor = p.accentSoft.toColor(),
                        unselectedIconColor = p.textSecondary.toColor(),
                        unselectedTextColor = p.textSecondary.toColor(),
                    )
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Rounded.Router, contentDescription = null) },
                        label = { Text(state.t(L10nKey.TAB_GATEWAY), fontSize = 11.5.sp) },
                        colors = navColors,
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Rounded.Dns, contentDescription = null) },
                        label = { Text(state.t(L10nKey.TAB_HOSTS), fontSize = 11.5.sp) },
                        colors = navColors,
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                        label = { Text(state.t(L10nKey.TAB_SETTINGS), fontSize = 11.5.sp) },
                        colors = navColors,
                    )
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                when (selectedTab) {
                    0 -> GatewayScreen(
                        state = state,
                        onToggleProxy = { enabled ->
                            if (enabled) onRequestNotificationPermission()
                            uiScope.launch { coordinator.setProxyEnabled(enabled) }
                        },
                        onProbeNow = {
                            uiScope.launch { coordinator.refreshEnvironmentAndProbe() }
                        },
                        onSyncDeviceNow = {
                            uiScope.launch { coordinator.syncCompanionRegistration(silent = false) }
                        },
                        onChangeHomeWifi = { hostId ->
                            coordinator.openSsidPickerForHost(hostId)
                        },
                        onOpenQrScanner = { coordinator.openQrDialog() },
                        onOpenHostEditor = { host -> editingHost = true to host },
                        onOpenWebUi = onOpenWebUi,
                        onOpenCaGuide = {
                            caError = null
                            showCaDialog = true
                        },
                        onRequestShizuku = { coordinator.requestShizukuPermission() },
                        onSelfGrantViaShizuku = {
                            uiScope.launch { coordinator.grantWriteSecureSettingsViaShizuku() }
                        },
                        onRecheckPrivileges = {
                            uiScope.launch { coordinator.refreshPrivilegeStatus() }
                        },
                        onEmergencyClearProxy = {
                            uiScope.launch { coordinator.emergencyClearSystemProxy() }
                        },
                        onCopyText = onCopyToClipboard,
                        onDismissError = { coordinator.dismissError() },
                    )
                    1 -> HostsScreen(
                        state = state,
                        onSelectHost = { coordinator.selectHost(it) },
                        onEditHost = { editingHost = true to it },
                        onDeleteHost = { coordinator.deleteHost(it) },
                        onAddHost = { editingHost = true to null },
                        onOpenQrScanner = { coordinator.openQrDialog() },
                    )
                    else -> SettingsScreen(
                        state = state,
                        onSelectTheme = { coordinator.updateTheme(it) },
                        onSelectIcon = { coordinator.switchAppIcon(it) },
                        onSelectLocale = { coordinator.updateLocale(it) },
                        onSelectBackend = { coordinator.updateBackendPreference(it) },
                        onUpdateHost = { updated -> coordinator.upsertHost(updated, probeAfter = false) },
                        onEmergencyClearProxy = {
                            uiScope.launch { coordinator.emergencyClearSystemProxy() }
                        },
                    )
                }
            }
        }

        // Non-blocking floating toast pill
        val toast = state.toastMessage
        if (toast != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 94.dp, start = 20.dp, end = 20.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(p.elevatedBg.toColor())
                    .border(1.dp, p.accent.toColor().copy(alpha = 0.55f), RoundedCornerShape(24.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(
                    text = toast,
                    color = p.textPrimary.toColor(),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }

    if (state.showQrPairingDialog) {
        QrScannerDialog(
            state = state,
            onSubmitQr = { raw ->
                coordinator.importQrString(raw).exceptionOrNull()?.message
            },
            onStartNativePairing = { raw ->
                coordinator.startNativePairing(raw) {
                    coordinator.closeQrDialog()
                }
            },
            onCancelPairing = { coordinator.cancelPendingPairing() },
            onScanNewQr = { coordinator.switchToQrScannerForNewPairing() },
            onDismissPairingError = { coordinator.dismissPairingError() },
            onCopyText = onCopyToClipboard,
            onDismiss = { coordinator.closeQrDialog() },
        )
    }

    val ssidPickerHost = state.pendingSsidPickerHost
    if (ssidPickerHost != null) {
        WifiSsidPickerDialog(
            state = state,
            host = ssidPickerHost,
            onRefreshWifi = { triggerScan ->
                uiScope.launch { coordinator.discoverWifiNetworks(triggerActiveScan = triggerScan) }
            },
            onSaveSsids = { picked ->
                coordinator.savePickedSsidsForHost(ssidPickerHost.id, picked)
            },
            onSkip = { coordinator.dismissSsidPicker() },
        )
    }

    if (editingHost.first) {
        HostEditorDialog(
            state = state,
            existing = editingHost.second,
            onSave = { updated -> coordinator.upsertHost(updated) },
            onDismiss = { editingHost = false to null },
        )
    }

    if (showCaDialog) {
        CaInstallGuideDialog(
            state = state,
            isDownloading = caDownloading,
            downloadError = caError,
            onDownloadAndInstall = {
                uiScope.launch {
                    caDownloading = true
                    caError = null
                    val certResult = coordinator.downloadGatewayCaCertificate()
                    certResult.fold(
                        onSuccess = { bytes ->
                            val installRes = onLaunchCaInstall(bytes)
                            installRes.onFailure { err ->
                                caError = err.message ?: "Failed to launch Android KeyChain installer."
                            }
                        },
                        onFailure = { err ->
                            caError = err.message ?: "Failed to download Gateway CA certificate."
                        },
                    )
                    caDownloading = false
                }
            },
            onOpenSecuritySettings = onOpenSecuritySettings,
            onCopyError = onCopyToClipboard,
            onDismissError = { caError = null },
            onDismiss = { showCaDialog = false },
        )
    }
}
