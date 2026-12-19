package network.shirabe.linker.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import network.shirabe.linker.core.HealthProbeSnapshot
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

data class WifiEnvironmentSnapshot(
    val isOnWifi: Boolean,
    val ssid: String?,
    val localIpv4: String,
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
            socket.connect(InetSocketAddress(cleanHost, port), timeoutMs)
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
        val localIp = if (isOnWifi) currentWifiIpv4() else ""

        WifiEnvironmentSnapshot(
            isOnWifi = isOnWifi,
            ssid = ssid,
            localIpv4 = localIp,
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

    companion object {
        fun sanitizeSsid(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val unquoted = raw.trim().removePrefix("\"").removeSuffix("\"")
            if (unquoted.isEmpty() || unquoted.equals("<unknown ssid>", ignoreCase = true)) {
                return null
            }
            return unquoted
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
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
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
