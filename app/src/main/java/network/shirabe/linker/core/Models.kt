package network.shirabe.linker.core

import kotlinx.serialization.Serializable
import java.net.URI
import java.util.UUID

/** Default fixed Kirika TUN DNS address (`10.233.0.2`), matching `TUN_DNS_V4` in Kirika Core. */
const val DEFAULT_KIRIKA_TUN_DNS_IPV4: String = "10.233.0.2"

/** Default LAN domains excluded from proxy forwarding so local services stay direct. */
val DEFAULT_EXCLUDED_LAN_DOMAINS: List<String> = listOf(
    "local",
    "lan",
    "home.arpa",
    "localhost",
    "internal",
    "ts.net",
)

/** Non-root, zero-VpnService-slot Android system proxy privilege backend preference. */
@Serializable
enum class ProxyBackendPreference(val wireValue: String) {
    AUTO("auto"),
    DIRECT_SECURE_SETTINGS("direct-secure-settings"),
    SHIZUKU("shizuku");

    companion object {
        fun fromWireValue(raw: String?): ProxyBackendPreference =
            entries.firstOrNull { it.wireValue == raw } ?: AUTO
    }
}

/**
 * Persisted Mac Gateway host profile (non-secret metadata only; private keys and bearer tokens
 * live exclusively in the hardware-backed Android Keystore AES-GCM vault, with zero biometrics).
 */
@Serializable
data class GatewayHostProfile(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String = "Mac Gateway",
    /** LAN IPv4/IPv6 or `.local` hostname of the Mac running Kirika Gateway Mode. */
    val hostAddress: String = "",
    /** Remote Access WebUI HTTPS port (default 9443). */
    val webUiPort: Int = 9443,
    /** Whether the WebUI origin uses HTTPS (`true`) or plain HTTP (`false`). */
    val webUiUsesHttps: Boolean = true,
    /** Local HTTP/mixed proxy port on the Mac (used by Android `Settings.Global.HTTP_PROXY`, default 7890). */
    val httpProxyPort: Int = 7890,
    /** Optional SHA-256 fingerprint of the Gateway CA / leaf certificate (64 lower hex chars) from QR pairing. */
    val gatewayCertFingerprint: String = "",
    /** Optional Wi-Fi SSIDs where proxy auto-activates. Empty list applies on any connected Wi-Fi. */
    val targetSsids: List<String> = emptyList(),
    /** Domain suffixes kept direct on LAN via `global_http_proxy_exclusion_list`. */
    val excludedDomains: List<String> = DEFAULT_EXCLUDED_LAN_DOMAINS,
    /** Automatic offline self-healing: clear `http_proxy` to `:0` when consecutive LAN probes fail. */
    val autoHealEnabled: Boolean = true,
    /** Consecutive failed health probes before auto-clearing global proxy (default 2). */
    val selfHealFailureThreshold: Int = 2,
    /** Optional native Kirika pairing identity (enables zero-manual-MAC auto-registration). */
    val pairedIdentity: PairedCompanionIdentity? = null,
    /** Latest Core-verified LAN device registration snapshot (authoritative IP + ARP MAC). */
    val lastRegistration: RegisteredDeviceSnapshot? = null,
    /** Wi-Fi network/prefix captured at pairing or authenticated registration. */
    val registeredLanCidr: String? = null,
) {
    val sanitizedHost: String
        get() = hostAddress.trim()

    val normalizedSsids: List<String>
        get() {
            val seen = LinkedHashSet<String>()
            for (raw in targetSsids) {
                val clean = raw.trim()
                if (clean.isNotEmpty()) seen.add(clean)
            }
            return seen.toList()
        }

    val clampedFailureThreshold: Int
        get() = selfHealFailureThreshold.coerceIn(1, 10)

    val formattedHostForUrl: String
        get() {
            val h = sanitizedHost
            return if (h.contains(":") && !h.startsWith("[")) "[$h]" else h
        }

    /** Canonical WebUI base URL (e.g. `https://192.168.1.50:9443`). */
    val webUiBaseUrl: String?
        get() {
            if (sanitizedHost.isEmpty() || webUiPort !in 1..65535) return null
            val scheme = if (webUiUsesHttps) "https" else "http"
            return "$scheme://$formattedHostForUrl:$webUiPort"
        }

    /** Direct LAN Gateway CA download URL (`/certificate/gateway.crt`). */
    val gatewayCaDownloadUrl: String?
        get() = webUiBaseUrl?.let { "$it/certificate/gateway.crt" }

    /** Direct MITM Root CA download URL (`/certificate/mitm-ca.crt`). */
    val mitmCaDownloadUrl: String?
        get() = webUiBaseUrl?.let { "$it/certificate/mitm-ca.crt" }

    /** Returns true if the current Wi-Fi SSID satisfies this profile's target SSID list. */
    fun matchesWifiSsid(currentSsid: String?): Boolean {
        val targets = normalizedSsids
        if (targets.isEmpty()) return true
        val ssid = currentSsid?.trim() ?: return false
        return targets.contains(ssid)
    }
}

/**
 * The entry to reuse when pairing with a Mac. The same Mac can come back under a new address, so its
 * identity goes before the address.
 */
fun List<GatewayHostProfile>.entryFor(coreInstanceIdHex: String, address: String): GatewayHostProfile? =
    firstOrNull { it.pairedIdentity?.coreInstanceIdHex == coreInstanceIdHex }
        ?: firstOrNull { it.sanitizedHost.equals(address, ignoreCase = true) }

/** Parsed QR payload imported from Shirabe Desktop or `rgst access pair open`. */
data class CompanionQRPayload(
    val sourceKind: SourceKind,
    val hostAddress: String,
    val webUiPort: Int,
    val webUiUsesHttps: Boolean,
    val httpProxyPort: Int? = null,
    val gatewayCertFingerprint: String? = null,
    val suggestedSsid: String? = null,
    val suggestedName: String? = null,
    val bearerToken: String? = null,
) {
    sealed class SourceKind {
        data class ShirabePairingLink(
            val fullPairingUrl: String,
            val scope: String,
        ) : SourceKind()

        data object CompanionBootstrap : SourceKind()
        data object PlainGatewayUrl : SourceKind()
    }

    companion object {
        fun parse(rawInput: String): CompanionQRPayload? {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty() || trimmed.length > 4096) return null

            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return null
            }
            val scheme = uri.scheme?.lowercase() ?: return null

            if (scheme == "shirabe-linker" || scheme == "shirabe-companion") {
                val normalizedPath = uri.path?.trimEnd('/')?.lowercase().orEmpty()
                if (normalizedPath == "/pair") {
                    return parseDedicatedPairingLink(uri)
                }
                return parseCompanionBootstrap(uri)
            }

            if (scheme == "https" || scheme == "http") {
                val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")
                if (host.isNullOrEmpty()) return null
                val isHttps = scheme == "https"
                val port = if (uri.port != -1) uri.port else if (isHttps) 443 else 80
                if (port !in 1..65535) return null

                val fragment = uri.rawFragment
                if (!fragment.isNullOrEmpty()) {
                    val parsedFragment = runCatching {
                        ParsedKirikaPairingFragment.parse(trimmed)
                    }.getOrNull()
                    if (parsedFragment != null) {
                        val nonZeroFp = parsedFragment.targetCertFpHex
                            .takeUnless { fp -> fp.all { it == '0' } }
                        return CompanionQRPayload(
                            sourceKind = SourceKind.ShirabePairingLink(
                                fullPairingUrl = trimmed,
                                scope = parsedFragment.scope.wireValue,
                            ),
                            hostAddress = host,
                            webUiPort = port,
                            webUiUsesHttps = isHttps,
                            gatewayCertFingerprint = nonZeroFp,
                            suggestedSsid = parsedFragment.suggestedSsid,
                            suggestedName = host,
                        )
                    }
                }

                return CompanionQRPayload(
                    sourceKind = SourceKind.PlainGatewayUrl,
                    hostAddress = host,
                    webUiPort = port,
                    webUiUsesHttps = isHttps,
                    suggestedName = host,
                )
            }

            return null
        }

        private fun parseDedicatedPairingLink(uri: URI): CompanionQRPayload? {
            val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")
            if (host.isNullOrEmpty()) return null
            if (uri.port != -1 && uri.port !in 1..65535) return null
            val port = if (uri.port != -1) uri.port else 443
            val rawFragment = uri.rawFragment
            if (rawFragment.isNullOrEmpty()) return null

            val formattedHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
            val canonicalHttpsUrl = "https://$formattedHost:$port/pair#$rawFragment"

            val parsedFragment = runCatching {
                ParsedKirikaPairingFragment.parse(canonicalHttpsUrl)
            }.getOrNull() ?: return null

            val nonZeroFp = parsedFragment.targetCertFpHex
                .takeUnless { fp -> fp.all { it == '0' } }

            return CompanionQRPayload(
                sourceKind = SourceKind.ShirabePairingLink(
                    fullPairingUrl = canonicalHttpsUrl,
                    scope = parsedFragment.scope.wireValue,
                ),
                hostAddress = host,
                webUiPort = port,
                webUiUsesHttps = true,
                gatewayCertFingerprint = nonZeroFp,
                suggestedSsid = parsedFragment.suggestedSsid,
                suggestedName = host,
            )
        }

        private fun parseCompanionBootstrap(uri: URI): CompanionQRPayload? {
            val params = LinkedHashMap<String, String>()
            uri.rawQuery?.takeIf { it.isNotEmpty() }?.let {
                params.putAll(parseQueryString(it))
            }
            uri.rawFragment?.takeIf { it.isNotEmpty() }?.let {
                params.putAll(parseQueryString(it))
            }
            val host = params["host"]?.trim()
            if (host.isNullOrEmpty()) return null

            val webPort = params["port"]?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 9443
            val proxyPort = params["proxy_port"]?.toIntOrNull()?.takeIf { it in 1..65535 }
            val usesHttps = params["tls"]?.lowercase() != "false"
            val fp = params["fp"]?.trim()?.lowercase()?.takeIf { candidate ->
                candidate.length == 64 && candidate.all { it in '0'..'9' || it in 'a'..'f' }
            }

            return CompanionQRPayload(
                sourceKind = SourceKind.CompanionBootstrap,
                hostAddress = host,
                webUiPort = webPort,
                webUiUsesHttps = usesHttps,
                httpProxyPort = proxyPort,
                gatewayCertFingerprint = fp,
                suggestedSsid = ParsedKirikaPairingFragment.sanitizeSuggestedSsid(params["ssid"]),
                suggestedName = params["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: host,
                bearerToken = params["token"]?.takeIf { it.isNotEmpty() },
            )
        }

        internal fun parseQueryString(query: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val key = ParsedKirikaPairingFragment.percentDecode(pair.substring(0, eq))
                val value = ParsedKirikaPairingFragment.percentDecode(pair.substring(eq + 1))
                out[key] = value
            }
            return out
        }
    }
}

/** Snapshot of a single LAN reachability probe against the Mac Gateway. */
data class HealthProbeSnapshot(
    val timestampMillis: Long = System.currentTimeMillis(),
    val reachable: Boolean,
    val latencyMs: Int?,
    val detail: String,
)

/**
 * Deterministic state machine driving automatic offline self-healing (1:1 parity with iOS).
 *
 * When the user enabled system proxy forwarding on Wi-Fi and the Mac goes offline (sleep /
 * shutdown / Gateway Mode off), consecutive probe failures emit [Action.PAUSE_PROXY],
 * clearing `Settings.Global.HTTP_PROXY` to `:0` so Android never loses internet access.
 * Once the Mac answers TCP probes again on a matching Wi-Fi network, [Action.RESTORE_PROXY]
 * automatically re-applies `<mac-lan-ip>:<http-proxy-port>`.
 */
class SelfHealStateMachine {
    enum class Phase {
        IDLE,
        HEALTHY,
        DEGRADED,
        AUTO_PAUSED,
    }

    enum class Action {
        NONE,
        PAUSE_PROXY,
        RESTORE_PROXY,
    }

    var phase: Phase = Phase.IDLE
        private set
    var consecutiveFailures: Int = 0
        private set
    var consecutiveSuccesses: Int = 0
        private set
    var lastProbe: HealthProbeSnapshot? = null
        private set

    fun reset() {
        phase = Phase.IDLE
        consecutiveFailures = 0
        consecutiveSuccesses = 0
        lastProbe = null
    }

    fun recordProbe(
        snapshot: HealthProbeSnapshot,
        autoHealEnabled: Boolean,
        failureThreshold: Int,
        userWantsProxyEnabled: Boolean,
        isOnTargetNetwork: Boolean,
    ): Action {
        lastProbe = snapshot
        val threshold = failureThreshold.coerceAtLeast(1)

        if (!userWantsProxyEnabled || !isOnTargetNetwork) {
            consecutiveFailures = 0
            consecutiveSuccesses = 0
            phase = if (snapshot.reachable) Phase.HEALTHY else Phase.IDLE
            return Action.NONE
        }

        return if (snapshot.reachable) {
            consecutiveFailures = 0
            consecutiveSuccesses += 1
            val wasAutoPaused = (phase == Phase.AUTO_PAUSED)
            phase = Phase.HEALTHY
            if (wasAutoPaused && autoHealEnabled) {
                Action.RESTORE_PROXY
            } else {
                Action.NONE
            }
        } else {
            consecutiveSuccesses = 0
            consecutiveFailures += 1
            if (autoHealEnabled && consecutiveFailures >= threshold) {
                val wasAlreadyPaused = (phase == Phase.AUTO_PAUSED)
                phase = Phase.AUTO_PAUSED
                if (wasAlreadyPaused) Action.NONE else Action.PAUSE_PROXY
            } else {
                phase = Phase.DEGRADED
                Action.NONE
            }
        }
    }

    /**
     * Handles network departure (leaving Wi-Fi or switching to a non-target SSID).
     * Because Android `Settings.Global.HTTP_PROXY` is system-wide, leaving the target Wi-Fi
     * MUST always clear `:0` when a proxy was applied.
     */
    fun recordNetworkDeparted(proxyCurrentlyApplied: Boolean): Action {
        consecutiveFailures = 0
        consecutiveSuccesses = 0
        phase = Phase.IDLE
        return if (proxyCurrentlyApplied) Action.PAUSE_PROXY else Action.NONE
    }
}
