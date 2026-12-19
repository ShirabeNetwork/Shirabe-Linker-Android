package network.shirabe.linker.core

import network.shirabe.linker.service.GatewayHealthProber
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetAddress

class CompanionHeartbeatPolicyTest {

    private fun sampleSnapshot(
        observedPeerIp: String = "192.168.1.88",
        observedPeerMac: String = "aa:bb:cc:dd:ee:ff",
        updatedUnixSecs: Long = 1_797_600_000L,
        masqueAvailable: Boolean = true,
        relayTokenExpiresUnixSecs: Long? = 1_797_600_300L,
    ): RegisteredDeviceSnapshot = RegisteredDeviceSnapshot(
        deviceId = "companion:android_01",
        observedPeerIp = observedPeerIp,
        observedPeerMac = observedPeerMac,
        registeredInDevices = true,
        managedInDhcp = true,
        updatedUnixSecs = updatedUnixSecs,
        masqueAvailable = masqueAvailable,
        relayTokenExpiresUnixSecs = relayTokenExpiresUnixSecs,
    )

    @Test
    fun skipsWhenUnpairedOffWifiOrHostUnreachable() {
        val baseNow = 1_797_600_500L

        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = false,
                currentWifiIpv4 = "192.168.1.99",
                currentSsid = "Home-5G",
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = null,
                lastRegistration = null,
                nowUnixSecs = baseNow,
                wifiJustReconnected = true,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = false,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.99",
                currentSsid = "Home-5G",
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = null,
                lastRegistration = null,
                nowUnixSecs = baseNow,
                wifiJustReconnected = true,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = false,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.99",
                currentSsid = "Home-5G",
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = null,
                lastRegistration = null,
                nowUnixSecs = baseNow,
                wifiJustReconnected = true,
            ),
        )
    }

    @Test
    fun triggersInitialRegistrationAndRespectsFiveSecondRetryDebounce() {
        val now = 1_797_600_100L

        // First attempt with no prior registration fires immediately.
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.InitialRegistration),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = null,
                lastRegistration = null,
                nowUnixSecs = now,
                wifiJustReconnected = false,
            ),
        )

        // Failed initial attempt must wait the 5s retry debounce even when IP/SSID are non-empty.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = now - 4L,
                lastRegistration = null,
                nowUnixSecs = now,
                wifiJustReconnected = false,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.InitialRegistration),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = now - 5L,
                lastRegistration = null,
                nowUnixSecs = now,
                wifiJustReconnected = false,
            ),
        )
    }

    @Test
    fun triggersWifiReconnectedForRandomizedMacRotationWithThreeSecondDebounce() {
        val snap = sampleSnapshot(updatedUnixSecs = 1_797_600_000L, relayTokenExpiresUnixSecs = 1_797_600_300L)
        val now = 1_797_600_030L // Registration and token are still very fresh.

        // Suppressed during 3s NetworkCallback flap floor.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 2L,
                lastRegistration = snap,
                nowUnixSecs = now,
                wifiJustReconnected = true,
            ),
        )

        // Fires once 3s floor passes even when IP and SSID are unchanged (catches randomized MAC rotation).
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.WifiReconnected),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 3L,
                lastRegistration = snap,
                nowUnixSecs = now,
                wifiJustReconnected = true,
            ),
        )
    }

    @Test
    fun triggersLanIpChangedOnDynamicDhcpRotationAndFallsBackToObservedPeerIp() {
        val snap = sampleSnapshot(observedPeerIp = "192.168.1.88", updatedUnixSecs = 1_797_600_000L)
        val now = 1_797_600_040L

        // DHCP changed IPv4 from 192.168.1.88 -> 192.168.1.142 (debounced below 3s).
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.142",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 2L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.LanIpChanged),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = " 192.168.1.142 ",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 3L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        // When lastReportedIpv4 is null (e.g. cold restart), falls back to lastRegistration.observedPeerIp.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = null,
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.LanIpChanged),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.201",
                currentSsid = null,
                lastReportedIpv4 = null,
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        // Blank/unavailable current IPv4 must NOT trigger a spurious LanIpChanged.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "   ",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )
    }

    @Test
    fun triggersSsidChangedOnlyForNonEmptyDifferentSsidWithThreeSecondDebounce() {
        val snap = sampleSnapshot(updatedUnixSecs = 1_797_600_000L)
        val now = 1_797_600_050L

        // Hidden / null SSID never fires SsidChanged.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = null,
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        // Switching Home-5G -> Studio-6G fires SsidChanged once 3s debounce passes.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Studio-6G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 2L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.SsidChanged),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Studio-6G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 3L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )

        // Newly visible SSID after previously null/empty lastReportedSsid reports once.
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.SsidChanged),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = null,
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = snap,
                nowUnixSecs = now,
            ),
        )
    }

    @Test
    fun triggersPeriodicRefreshForMasque75SecondLeadWindowAnd180SecondFallback() {
        // Case 1: MASQUE available with 5-minute token expiring at t = 1_797_600_300 -> lead boundary at 1_797_600_225.
        val masqueSnap = sampleSnapshot(
            updatedUnixSecs = 1_797_600_000L,
            masqueAvailable = true,
            relayTokenExpiresUnixSecs = 1_797_600_300L,
        )

        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = 1_797_600_000L,
                lastRegistration = masqueSnap,
                nowUnixSecs = 1_797_600_224L,
            ),
        )

        // Inside 75s lead window, but debounced if retried within 5s.
        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = 1_797_600_221L,
                lastRegistration = masqueSnap,
                nowUnixSecs = 1_797_600_225L,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.PeriodicRefresh),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = 1_797_600_220L,
                lastRegistration = masqueSnap,
                nowUnixSecs = 1_797_600_225L,
            ),
        )

        // Case 2: Non-MASQUE fallback registration age (180s).
        val lanOnlySnap = sampleSnapshot(
            updatedUnixSecs = 1_797_600_000L,
            masqueAvailable = false,
            relayTokenExpiresUnixSecs = null,
        )

        assertEquals(
            CompanionHeartbeatTrigger.Skip,
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = 1_797_600_000L,
                lastRegistration = lanOnlySnap,
                nowUnixSecs = 1_797_600_180L,
            ),
        )

        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.PeriodicRefresh),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = 1_797_600_000L,
                lastRegistration = lanOnlySnap,
                nowUnixSecs = 1_797_600_181L,
            ),
        )
    }

    @Test
    fun enforcesPriorityOrderAndSurvivesBackwardClockJump() {
        val staleSnap = sampleSnapshot(
            observedPeerIp = "192.168.1.88",
            updatedUnixSecs = 1_797_600_000L,
            masqueAvailable = false,
            relayTokenExpiresUnixSecs = null,
        )
        val now = 1_797_600_500L

        // WifiReconnected outranks LanIpChanged / SsidChanged / PeriodicRefresh.
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.WifiReconnected),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.99",
                currentSsid = "Office-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = staleSnap,
                nowUnixSecs = now,
                wifiJustReconnected = true,
            ),
        )

        // LanIpChanged outranks SsidChanged / PeriodicRefresh.
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.LanIpChanged),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.99",
                currentSsid = "Office-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now - 10L,
                lastRegistration = staleSnap,
                nowUnixSecs = now,
                wifiJustReconnected = false,
            ),
        )

        // Large backward NTP clock jump must not permanently wedge debounce.
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.PeriodicRefresh),
            CompanionHeartbeatPolicy.evaluate(
                isOnWiFi = true,
                isHostReachable = true,
                hasPairedIdentity = true,
                currentWifiIpv4 = "192.168.1.88",
                currentSsid = "Home-5G",
                lastReportedIpv4 = "192.168.1.88",
                lastReportedSsid = "Home-5G",
                lastSyncAttemptUnixSecs = now + 3_600L,
                lastRegistration = staleSnap,
                nowUnixSecs = now,
                wifiJustReconnected = false,
            ),
        )
    }

    @Test
    fun extractsPreferredLanIpv4FromLinkAddressesIgnoringIpv6LoopbackAndLinkLocal() {
        val addrs = listOf(
            InetAddress.getByName("fe80::1"),
            InetAddress.getByName("fd00::88"),
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("169.254.12.34"),
            InetAddress.getByName("100.64.0.12"),
            InetAddress.getByName("192.168.1.142"),
        )
        assertEquals("192.168.1.142", GatewayHealthProber.extractPreferredIpv4(addrs))

        // Falls back to CGNAT / non-site-local routable IPv4 when no RFC1918 address exists.
        val cgnatOnly = listOf(
            InetAddress.getByName("169.254.1.2"),
            InetAddress.getByName("100.64.10.5"),
        )
        assertEquals("100.64.10.5", GatewayHealthProber.extractPreferredIpv4(cgnatOnly))

        // Returns empty when only IPv6 / loopback / link-local exist.
        val nonUsable = listOf(
            InetAddress.getByName("::1"),
            InetAddress.getByName("127.0.0.1"),
            InetAddress.getByName("169.254.5.6"),
        )
        assertEquals("", GatewayHealthProber.extractPreferredIpv4(nonUsable))
    }
}
