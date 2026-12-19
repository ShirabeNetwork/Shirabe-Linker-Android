package network.shirabe.linker.proxy

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.provider.Settings
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import network.shirabe.linker.BuildConfig
import network.shirabe.linker.core.ProxyBackendPreference
import network.shirabe.linker.core.ProxySpec
import network.shirabe.linker.core.WifiDiscoveryResult
import network.shirabe.linker.core.WifiDiscoverySource
import network.shirabe.linker.core.WifiShellOutputParser
import rikka.shizuku.Shizuku

enum class ActivePrivilegeBackend {
    NONE,
    DIRECT_WRITE_SECURE_SETTINGS,
    SHIZUKU,
}

data class ProxyPrivilegeStatus(
    val hasWriteSecureSettings: Boolean,
    val shizukuInstalled: Boolean,
    val shizukuBinderAlive: Boolean,
    val shizukuPermissionGranted: Boolean,
    val activeBackend: ActivePrivilegeBackend,
    val currentGlobalHttpProxy: String?,
) {
    val isReady: Boolean
        get() = activeBackend != ActivePrivilegeBackend.NONE

    val isGlobalProxyActive: Boolean
        get() = ProxySpec.isProxyActiveValue(currentGlobalHttpProxy)
}

data class ProxyOperationResult(
    val success: Boolean,
    val backendUsed: ActivePrivilegeBackend,
    val readBackValue: String?,
    val errorMessage: String? = null,
)

/**
 * Unified Zero-VPN-Slot Android system proxy controller.
 *
 * Strictly uses `Settings.Global.HTTP_PROXY` (`<host>:<port>` / `:0`) via either:
 * 1. Direct `WRITE_SECURE_SETTINGS` (granted once via ADB or self-granted via Shizuku), or
 * 2. Shizuku privileged `UserService`.
 *
 * NEVER uses `VpnService`.
 */
interface SystemProxyController {
    suspend fun inspectStatus(preference: ProxyBackendPreference = ProxyBackendPreference.AUTO): ProxyPrivilegeStatus
    suspend fun applyProxy(
        spec: ProxySpec,
        preference: ProxyBackendPreference = ProxyBackendPreference.AUTO,
    ): ProxyOperationResult

    suspend fun clearProxy(
        preference: ProxyBackendPreference = ProxyBackendPreference.AUTO,
    ): ProxyOperationResult

    suspend fun grantWriteSecureSettingsViaShizuku(): ProxyOperationResult
    suspend fun discoverWifiViaShizuku(): WifiDiscoveryResult?
    suspend fun readCurrentWifiSsidViaShizuku(): String?
    fun requestShizukuPermission(requestCode: Int = SHIZUKU_PERMISSION_REQUEST_CODE): Boolean

    companion object {
        const val SHIZUKU_PERMISSION_REQUEST_CODE: Int = 9443
    }
}

class AndroidSystemProxyController(
    context: Context,
) : SystemProxyController {
    private val appContext = context.applicationContext

    override suspend fun inspectStatus(preference: ProxyBackendPreference): ProxyPrivilegeStatus =
        withContext(Dispatchers.IO) {
            val directGranted = hasWriteSecureSettings()
            val shizukuInstalled = isShizukuInstalled()
            val shizukuAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
            val shizukuGranted = shizukuAlive && checkShizukuPermission()
            val currentProxy = readGlobalHttpProxy()

            val active = selectBackend(
                preference = preference,
                directGranted = directGranted,
                shizukuGranted = shizukuGranted,
            )

            ProxyPrivilegeStatus(
                hasWriteSecureSettings = directGranted,
                shizukuInstalled = shizukuInstalled,
                shizukuBinderAlive = shizukuAlive,
                shizukuPermissionGranted = shizukuGranted,
                activeBackend = active,
                currentGlobalHttpProxy = currentProxy,
            )
        }

    override suspend fun applyProxy(
        spec: ProxySpec,
        preference: ProxyBackendPreference,
    ): ProxyOperationResult = withContext(Dispatchers.IO) {
        val status = inspectStatus(preference)
        when (status.activeBackend) {
            ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS -> applyDirect(spec)
            ActivePrivilegeBackend.SHIZUKU -> applyViaShizuku(spec)
            ActivePrivilegeBackend.NONE -> ProxyOperationResult(
                success = false,
                backendUsed = ActivePrivilegeBackend.NONE,
                readBackValue = status.currentGlobalHttpProxy,
                errorMessage = "Missing WRITE_SECURE_SETTINGS and Shizuku authorization. Authorize Shizuku or run: ${ProxySpec.ADB_GRANT_COMMAND}",
            )
        }
    }

    override suspend fun clearProxy(preference: ProxyBackendPreference): ProxyOperationResult =
        withContext(Dispatchers.IO) {
            val status = inspectStatus(preference)
            when (status.activeBackend) {
                ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS -> clearDirect()
                ActivePrivilegeBackend.SHIZUKU -> clearViaShizuku()
                ActivePrivilegeBackend.NONE -> ProxyOperationResult(
                    success = false,
                    backendUsed = ActivePrivilegeBackend.NONE,
                    readBackValue = status.currentGlobalHttpProxy,
                    errorMessage = "Cannot clear global proxy without WRITE_SECURE_SETTINGS or Shizuku. Manual fallback: ${ProxySpec.ADB_CLEAR_PROXY_COMMAND}",
                )
            }
        }

    override suspend fun grantWriteSecureSettingsViaShizuku(): ProxyOperationResult =
        withContext(Dispatchers.IO) {
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false)) {
                return@withContext ProxyOperationResult(
                    success = false,
                    backendUsed = ActivePrivilegeBackend.NONE,
                    readBackValue = readGlobalHttpProxy(),
                    errorMessage = "Shizuku service is not running.",
                )
            }
            if (!checkShizukuPermission()) {
                return@withContext ProxyOperationResult(
                    success = false,
                    backendUsed = ActivePrivilegeBackend.NONE,
                    readBackValue = readGlobalHttpProxy(),
                    errorMessage = "Shizuku permission has not been granted to Shirabe Linker yet.",
                )
            }
            val res = withShizukuUserService { svc ->
                svc.grantWriteSecureSettings(appContext.packageName)
            }
            val ok = res == "OK" && hasWriteSecureSettings()
            ProxyOperationResult(
                success = ok,
                backendUsed = ActivePrivilegeBackend.SHIZUKU,
                readBackValue = readGlobalHttpProxy(),
                errorMessage = if (ok) null else "Shizuku self-grant failed: $res",
            )
        }

    override suspend fun discoverWifiViaShizuku(): WifiDiscoveryResult? =
        withContext(Dispatchers.IO) {
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false) || !checkShizukuPermission()) {
                return@withContext null
            }
            var statusRaw = ""
            var scanRaw = ""
            val bindRes = withShizukuUserService { svc ->
                statusRaw = svc.readWifiStatus().orEmpty()
                scanRaw = svc.listWifiScanResults().orEmpty()
                "OK"
            }
            if (bindRes != "OK") {
                return@withContext null
            }
            val statusOk = statusRaw.startsWith("OK\n")
            val scanOk = scanRaw.startsWith("OK\n")
            if (!statusOk && !scanOk) {
                return@withContext null
            }
            val statusBody = if (statusOk) statusRaw.removePrefix("OK\n") else ""
            val scanBody = if (scanOk) scanRaw.removePrefix("OK\n") else ""
            val connectedSsid = WifiShellOutputParser.parseWifiStatusSsid(statusBody)
            val connectedRssi = WifiShellOutputParser.parseWifiStatusRssi(statusBody)
            val scanned = WifiShellOutputParser.parseWifiScanResults(scanBody)
            val merged = WifiShellOutputParser.mergeDiscoveredNetworks(
                connectedSsid = connectedSsid,
                connectedRssi = connectedRssi,
                scanned = scanned,
            )
            WifiDiscoveryResult(
                networks = merged,
                connectedSsid = connectedSsid,
                source = WifiDiscoverySource.SHIZUKU,
                needsLocationPermission = false,
            )
        }

    override suspend fun readCurrentWifiSsidViaShizuku(): String? =
        withContext(Dispatchers.IO) {
            if (!runCatching { Shizuku.pingBinder() }.getOrDefault(false) || !checkShizukuPermission()) {
                return@withContext null
            }
            val res = withShizukuUserService { svc ->
                svc.readWifiStatus().orEmpty()
            }
            if (!res.startsWith("OK\n")) return@withContext null
            WifiShellOutputParser.parseWifiStatusSsid(res.removePrefix("OK\n"))
        }

    override fun requestShizukuPermission(requestCode: Int): Boolean {
        return try {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(requestCode)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun applyDirect(spec: ProxySpec): ProxyOperationResult {
        return try {
            val cr = appContext.contentResolver
            Settings.Global.putString(cr, Settings.Global.HTTP_PROXY, spec.globalHttpProxyValue)
            Settings.Global.putString(cr, GLOBAL_HTTP_PROXY_HOST, spec.host)
            Settings.Global.putString(cr, GLOBAL_HTTP_PROXY_PORT, spec.port.toString())
            Settings.Global.putString(cr, GLOBAL_HTTP_PROXY_EXCLUSION_LIST, spec.exclusionListCsv)
            val readBack = readGlobalHttpProxy()
            val ok = readBack == spec.globalHttpProxyValue
            ProxyOperationResult(
                success = ok,
                backendUsed = ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS,
                readBackValue = readBack,
                errorMessage = if (ok) null else "Global HTTP_PROXY readback mismatch: expected ${spec.globalHttpProxyValue}, got $readBack",
            )
        } catch (e: Exception) {
            ProxyOperationResult(
                success = false,
                backendUsed = ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS,
                readBackValue = readGlobalHttpProxy(),
                errorMessage = e.message ?: "Failed to write Settings.Global.HTTP_PROXY",
            )
        }
    }

    private fun clearDirect(): ProxyOperationResult {
        return try {
            val cr = appContext.contentResolver
            Settings.Global.putString(cr, Settings.Global.HTTP_PROXY, ProxySpec.CLEAR_PROXY_VALUE)
            Settings.Global.putString(cr, GLOBAL_HTTP_PROXY_HOST, "")
            Settings.Global.putString(cr, GLOBAL_HTTP_PROXY_PORT, "0")
            Settings.Global.putString(cr, GLOBAL_HTTP_PROXY_EXCLUSION_LIST, "")
            val readBack = readGlobalHttpProxy()
            val ok = !ProxySpec.isProxyActiveValue(readBack)
            ProxyOperationResult(
                success = ok,
                backendUsed = ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS,
                readBackValue = readBack,
                errorMessage = if (ok) null else "Failed to clear HTTP_PROXY (still $readBack)",
            )
        } catch (e: Exception) {
            ProxyOperationResult(
                success = false,
                backendUsed = ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS,
                readBackValue = readGlobalHttpProxy(),
                errorMessage = e.message ?: "Failed to clear Settings.Global.HTTP_PROXY",
            )
        }
    }

    private suspend fun applyViaShizuku(spec: ProxySpec): ProxyOperationResult {
        val res = withShizukuUserService { svc ->
            svc.applyGlobalProxy(spec.globalHttpProxyValue, spec.exclusionListCsv)
        }
        val readBack = readGlobalHttpProxy()
        val ok = res == "OK" && readBack == spec.globalHttpProxyValue
        return ProxyOperationResult(
            success = ok,
            backendUsed = ActivePrivilegeBackend.SHIZUKU,
            readBackValue = readBack,
            errorMessage = if (ok) null else "Shizuku apply proxy failed ($res; readback=$readBack)",
        )
    }

    private suspend fun clearViaShizuku(): ProxyOperationResult {
        val res = withShizukuUserService { svc ->
            svc.clearGlobalProxy()
        }
        val readBack = readGlobalHttpProxy()
        val ok = res == "OK" && !ProxySpec.isProxyActiveValue(readBack)
        return ProxyOperationResult(
            success = ok,
            backendUsed = ActivePrivilegeBackend.SHIZUKU,
            readBackValue = readBack,
            errorMessage = if (ok) null else "Shizuku clear proxy failed ($res; readback=$readBack)",
        )
    }

    private suspend fun withShizukuUserService(
        block: (IShizukuProxyService) -> String,
    ): String {
        val deferred = CompletableDeferred<IShizukuProxyService?>()
        val userServiceArgs = Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, ShizukuProxyUserService::class.java.name),
        )
            .daemon(false)
            .processNameSuffix("shizuku_proxy")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val iface = if (service != null && service.pingBinder()) {
                    IShizukuProxyService.Stub.asInterface(service)
                } else {
                    null
                }
                deferred.complete(iface)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!deferred.isCompleted) deferred.complete(null)
            }
        }

        return try {
            Shizuku.bindUserService(userServiceArgs, connection)
            val svc = withTimeoutOrNull(5_000L) { deferred.await() }
                ?: return "ERR:shizuku bind timeout"
            block(svc)
        } catch (t: Throwable) {
            "ERR:${t.message ?: t.javaClass.simpleName}"
        } finally {
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
        }
    }

    private fun hasWriteSecureSettings(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED

    private fun isShizukuInstalled(): Boolean =
        try {
            appContext.packageManager.getPackageInfo(SHIZUKU_MANAGER_PACKAGE, 0)
            true
        } catch (_: Exception) {
            false
        }

    private fun checkShizukuPermission(): Boolean =
        try {
            !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

    private fun readGlobalHttpProxy(): String? =
        runCatching {
            Settings.Global.getString(appContext.contentResolver, Settings.Global.HTTP_PROXY)
        }.getOrNull()

    companion object {
        private const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        private const val GLOBAL_HTTP_PROXY_HOST = "global_http_proxy_host"
        private const val GLOBAL_HTTP_PROXY_PORT = "global_http_proxy_port"
        private const val GLOBAL_HTTP_PROXY_EXCLUSION_LIST = "global_http_proxy_exclusion_list"

        fun selectBackend(
            preference: ProxyBackendPreference,
            directGranted: Boolean,
            shizukuGranted: Boolean,
        ): ActivePrivilegeBackend = when (preference) {
            ProxyBackendPreference.AUTO -> when {
                directGranted -> ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS
                shizukuGranted -> ActivePrivilegeBackend.SHIZUKU
                else -> ActivePrivilegeBackend.NONE
            }
            ProxyBackendPreference.DIRECT_SECURE_SETTINGS ->
                if (directGranted) ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS
                else ActivePrivilegeBackend.NONE
            ProxyBackendPreference.SHIZUKU ->
                if (shizukuGranted) ActivePrivilegeBackend.SHIZUKU
                else ActivePrivilegeBackend.NONE
        }
    }
}
