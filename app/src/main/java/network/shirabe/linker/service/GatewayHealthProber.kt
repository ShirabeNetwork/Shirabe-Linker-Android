package network.shirabe.linker.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import network.shirabe.linker.core.DiscoveredWifiNetwork
import network.shirabe.linker.core.HealthProbeSnapshot
import network.shirabe.linker.core.WifiDiscoveryResult
import network.shirabe.linker.core.WifiDiscoverySource
import network.shirabe.linker.core.WifiShellOutputParser
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

data class WifiEnvironmentSnapshot(
    val isOnWifi: Boolean,
    val ssid: String?,
    val localIpv4: String,
    val prefixLength: Int? = null,
    val network: Network? = null,
)

/**
 * Off-main-thread TCP reachability prober and Wi-Fi network inspector.
 *
 * Gracefully handles Android's Location / SSID visibility restrictions: when the OS hides
 * SSID (`<unknown ssid>`), `ssid` is reported as `null` without crashing, and hosts with an
 * empty target SSID list still operate seamlessly on any Wi-Fi network.
 */
class GatewayHealthProber(context: Context) {
    private val appContext = context.applicationContext

    suspend fun probeTcp(
        host: String,
        port: Int,
        timeoutMs: Int = 3_000,
        network: Network? = null,
    ): HealthProbeSnapshot = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() || port !in 1..65535) {
            return@withContext HealthProbeSnapshot(
                reachable = false,
                latencyMs = null,
                detail = "Invalid host or port",
            )
        }
        val startNs = System.nanoTime()
        val socket = Socket()
        try {
            network?.bindSocket(socket)
            val address = network?.getByName(cleanHost) ?: InetAddress.getByName(cleanHost)
            socket.connect(InetSocketAddress(address, port), timeoutMs)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceAtLeast(1)
            HealthProbeSnapshot(
                reachable = true,
                latencyMs = elapsedMs,
                detail = "TCP $cleanHost:$port ready ($elapsedMs ms)",
            )
        } catch (e: Exception) {
            HealthProbeSnapshot(
                reachable = false,
                latencyMs = null,
                detail = e.message?.take(140) ?: e.javaClass.simpleName,
            )
        } finally {
            runCatching { socket.close() }
        }
    }

    suspend fun inspectWifiEnvironment(): WifiEnvironmentSnapshot = withContext(Dispatchers.IO) {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = cm?.activeNetwork
        val caps = activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val isOnWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true

        val ssid = if (isOnWifi) readCurrentSsid(caps) else null
        val linkProps = if (isOnWifi) {
            activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
        } else {
            null
        }
        val localIp = if (isOnWifi) {
            extractWifiIpv4(linkProps)
        } else {
            ""
        }

        WifiEnvironmentSnapshot(
            isOnWifi = isOnWifi,
            ssid = ssid,
            localIpv4 = localIp,
            prefixLength = linkProps?.linkAddresses?.firstOrNull { it.address.hostAddress == localIp }?.prefixLength,
            network = activeNetwork.takeIf { isOnWifi },
        )
    }

    /**
     * Standard Android `WifiManager` / `ConnectivityManager` Wi-Fi discovery fallback (Path B).
     * Never prompts for permissions directly — reports [WifiDiscoveryResult.needsLocationPermission]
     * when `ACCESS_FINE_LOCATION` has not yet been granted so UI can request it on-demand on user tap.
     */
    @Suppress("DEPRECATION")
    suspend fun discoverWifiViaWifiManager(
        triggerActiveScan: Boolean = false,
    ): WifiDiscoveryResult = withContext(Dispatchers.IO) {
        val hasFineLocation = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED

        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val isOnWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        val connectedSsid = if (isOnWifi) readCurrentSsid(caps) else null
        val connectedRssi = if (isOnWifi) readCurrentRssi(caps) else null

        if (!hasFineLocation) {
            return@withContext WifiDiscoveryResult(
                networks = WifiShellOutputParser.mergeDiscoveredNetworks(
                    connectedSsid = connectedSsid,
                    connectedRssi = connectedRssi,
                    scanned = emptyList(),
                ),
                connectedSsid = connectedSsid,
                source = WifiDiscoverySource.WIFI_MANAGER,
                needsLocationPermission = true,
            )
        }

        val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return@withContext WifiDiscoveryResult(
                networks = WifiShellOutputParser.mergeDiscoveredNetworks(
                    connectedSsid = connectedSsid,
                    connectedRssi = connectedRssi,
                    scanned = emptyList(),
                ),
                connectedSsid = connectedSsid,
                source = WifiDiscoverySource.WIFI_MANAGER,
                needsLocationPermission = false,
            )

        if (triggerActiveScan) {
            val started = runCatching { wm.startScan() }.getOrDefault(false)
            if (started) {
                delay(800L)
            }
        }

        val scanEntries = runCatching {
            if (ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                emptyList()
            } else {
                wm.scanResults.orEmpty()
            }
        }.getOrDefault(emptyList())

        val scanned = scanEntries.mapNotNull { sr ->
            val rawSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sr.wifiSsid?.bytes?.takeIf { it.isNotEmpty() }?.toString(Charsets.UTF_8)
            } else {
                sr.SSID
            }
            val clean = WifiShellOutputParser.sanitizeScannedSsid(rawSsid) ?: return@mapNotNull null
            DiscoveredWifiNetwork(
                ssid = clean,
                rssiDbm = sr.level.takeIf { it in -127..0 },
                isConnected = false,
            )
        }

        val merged = WifiShellOutputParser.mergeDiscoveredNetworks(
            connectedSsid = connectedSsid,
            connectedRssi = connectedRssi,
            scanned = scanned,
        )
        WifiDiscoveryResult(
            networks = merged,
            connectedSsid = connectedSsid,
            source = WifiDiscoverySource.WIFI_MANAGER,
            needsLocationPermission = false,
        )
    }

    @Suppress("DEPRECATION")
    private fun readCurrentSsid(caps: NetworkCapabilities?): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val transportInfo = caps?.transportInfo
            if (transportInfo is WifiInfo) {
                sanitizeSsid(transportInfo.ssid)?.let { return it }
            }
        }
        return try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            sanitizeSsid(wm?.connectionInfo?.ssid)
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun readCurrentRssi(caps: NetworkCapabilities?): Int? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val transportInfo = caps?.transportInfo
            if (transportInfo is WifiInfo && transportInfo.rssi in -127..-1) {
                return transportInfo.rssi
            }
        }
        return try {
            val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wm?.connectionInfo?.rssi?.takeIf { it in -127..-1 }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        fun sanitizeSsid(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val unquoted = raw.trim().removePrefix("\"").removeSuffix("\"")
            if (unquoted.isEmpty() || unquoted.equals("<unknown ssid>", ignoreCase = true)) {
                return null
            }
            return unquoted
        }

        /**
         * Extracts the primary non-loopback, non-link-local IPv4 address from [addresses]
         * (e.g., from Android [LinkProperties.getLinkAddresses]), preferring site-local LAN IPv4.
         */
        fun extractPreferredIpv4(addresses: Iterable<InetAddress>): String {
            var fallback = ""
            for (addr in addresses) {
                if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                val ip = addr.hostAddress?.trim().orEmpty()
                if (ip.isEmpty()) continue
                if (addr.isSiteLocalAddress) {
                    return ip
                }
                if (fallback.isEmpty()) {
                    fallback = ip
                }
            }
            return fallback
        }

        /** Extracts the live Wi-Fi IPv4 address from Android [LinkProperties.getLinkAddresses]. */
        fun extractWifiIpv4(linkProperties: LinkProperties?): String {
            val addrs = linkProperties?.linkAddresses?.mapNotNull { it.address } ?: return ""
            return extractPreferredIpv4(addrs)
        }

        fun currentWifiIpv4(): String {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
                var fallback = ""
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase()
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val ip = addr.hostAddress.orEmpty()
                            if (name.startsWith("wlan") || name.startsWith("wifi")) {
                                return ip
                            }
                            if (fallback.isEmpty() && addr.isSiteLocalAddress) {
                                fallback = ip
                            }
                        }
                    }
                }
                fallback
            } catch (_: Exception) {
                ""
            }
        }
    }
}
