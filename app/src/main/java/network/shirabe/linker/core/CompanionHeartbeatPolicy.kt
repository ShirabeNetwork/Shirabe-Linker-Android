package network.shirabe.linker.core

import kotlin.math.abs

/**
 * Reason why a proactive `NetworkService/SelfRegisterCompanionDevice` heartbeat should execute now.
 *
 * Keeps Kirika Core's Observer & Gateway device attribution accurate across Android randomized
 * Wi-Fi MAC rotation, dynamic DHCP IPv4 changes, SSID transitions, and relay bearer token renewal
 * without occupying Android's VPN slot. A heartbeat by itself never replaces that token.
 */
enum class CompanionHeartbeatReason {
    InitialRegistration,
    WifiReconnected,
    LanIpChanged,
    SsidChanged,
    PeriodicRefresh,
}

/** Deterministic evaluation output from [CompanionHeartbeatPolicy.evaluate]. */
sealed class CompanionHeartbeatTrigger {
    data object Skip : CompanionHeartbeatTrigger()
    data class SyncNow(val reason: CompanionHeartbeatReason) : CompanionHeartbeatTrigger()
}

/**
 * Pure-Kotlin, zero-Android-dependency policy deciding whether `SelfRegisterCompanionDevice`
 * should fire immediately on a Wi-Fi transition, dynamic DHCP IPv4 change, SSID change,
 * foreground resume, or periodic heartbeat tick.
 */
object CompanionHeartbeatPolicy {
    const val DEFAULT_MIN_RETRY_INTERVAL_SECONDS: Long = 5L
    const val DEFAULT_MIN_IMMEDIATE_INTERVAL_SECONDS: Long = 3L
    const val DEFAULT_RELAY_TOKEN_LEAD_SECONDS: Long = 75L
    const val DEFAULT_FALLBACK_REGISTRATION_AGE_SECONDS: Long = 180L

    fun evaluate(
        isOnWiFi: Boolean,
        isHostReachable: Boolean,
        hasPairedIdentity: Boolean,
        currentWifiIpv4: String,
        currentSsid: String?,
        lastReportedIpv4: String?,
        lastReportedSsid: String?,
        lastSyncAttemptUnixSecs: Long?,
        lastRegistration: RegisteredDeviceSnapshot?,
        nowUnixSecs: Long,
        wifiJustReconnected: Boolean = false,
        minRetryIntervalSeconds: Long = DEFAULT_MIN_RETRY_INTERVAL_SECONDS,
        minImmediateIntervalSeconds: Long = DEFAULT_MIN_IMMEDIATE_INTERVAL_SECONDS,
        relayTokenLeadSeconds: Long = DEFAULT_RELAY_TOKEN_LEAD_SECONDS,
        fallbackRegistrationAgeSeconds: Long = DEFAULT_FALLBACK_REGISTRATION_AGE_SECONDS,
    ): CompanionHeartbeatTrigger {
        if (!hasPairedIdentity || !isOnWiFi || !isHostReachable) {
            return CompanionHeartbeatTrigger.Skip
        }

        val cleanCurrentIpv4 = currentWifiIpv4.trim()
        val lastKnownIpv4 = lastReportedIpv4?.trim()?.takeIf { it.isNotEmpty() }
            ?: lastRegistration?.observedPeerIp?.trim()?.takeIf { it.isNotEmpty() }
        val lanIpChanged = cleanCurrentIpv4.isNotEmpty() && lastKnownIpv4 != cleanCurrentIpv4

        val cleanCurrentSsid = currentSsid?.trim().orEmpty()
        val cleanLastSsid = lastReportedSsid?.trim().orEmpty()
        val ssidChanged = cleanCurrentSsid.isNotEmpty() && cleanCurrentSsid != cleanLastSsid

        val reason = when {
            lastRegistration == null -> CompanionHeartbeatReason.InitialRegistration
            wifiJustReconnected -> CompanionHeartbeatReason.WifiReconnected
            lanIpChanged -> CompanionHeartbeatReason.LanIpChanged
            ssidChanged -> CompanionHeartbeatReason.SsidChanged
            lastRegistration.needsRefresh(
                nowUnixSecs = nowUnixSecs,
                relayTokenLeadSeconds = relayTokenLeadSeconds,
                fallbackRegistrationAgeSeconds = fallbackRegistrationAgeSeconds,
            ) -> CompanionHeartbeatReason.PeriodicRefresh
            else -> return CompanionHeartbeatTrigger.Skip
        }

        val debounceFloor = when (reason) {
            CompanionHeartbeatReason.WifiReconnected,
            CompanionHeartbeatReason.LanIpChanged,
            CompanionHeartbeatReason.SsidChanged -> minImmediateIntervalSeconds.coerceAtLeast(0L)
            CompanionHeartbeatReason.InitialRegistration,
            CompanionHeartbeatReason.PeriodicRefresh -> minRetryIntervalSeconds.coerceAtLeast(0L)
        }

        if (lastSyncAttemptUnixSecs != null) {
            val elapsed = abs(nowUnixSecs - lastSyncAttemptUnixSecs)
            if (elapsed < debounceFloor) {
                return CompanionHeartbeatTrigger.Skip
            }
        }

        return CompanionHeartbeatTrigger.SyncNow(reason)
    }
}
