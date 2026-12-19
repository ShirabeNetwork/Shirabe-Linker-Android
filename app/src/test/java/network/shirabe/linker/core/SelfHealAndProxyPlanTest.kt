package network.shirabe.linker.core

import network.shirabe.linker.proxy.ActivePrivilegeBackend
import network.shirabe.linker.proxy.AndroidSystemProxyController
import network.shirabe.linker.service.GatewayHealthProber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfHealAndProxyPlanTest {

    @Test
    fun selfHealStateMachineClearsOnThresholdAndRestoresOnRecovery() {
        val sm = SelfHealStateMachine()

        val fail1 = sm.recordProbe(
            snapshot = HealthProbeSnapshot(reachable = false, latencyMs = null, detail = "timeout"),
            autoHealEnabled = true,
            failureThreshold = 2,
            userWantsProxyEnabled = true,
            isOnTargetNetwork = true,
        )
        assertEquals(SelfHealStateMachine.Action.NONE, fail1)
        assertEquals(SelfHealStateMachine.Phase.DEGRADED, sm.phase)

        val fail2 = sm.recordProbe(
            snapshot = HealthProbeSnapshot(reachable = false, latencyMs = null, detail = "timeout"),
            autoHealEnabled = true,
            failureThreshold = 2,
            userWantsProxyEnabled = true,
            isOnTargetNetwork = true,
        )
        assertEquals(SelfHealStateMachine.Action.PAUSE_PROXY, fail2)
        assertEquals(SelfHealStateMachine.Phase.AUTO_PAUSED, sm.phase)

        // Subsequent failures while already paused must NOT re-emit PAUSE_PROXY
        val fail3 = sm.recordProbe(
            snapshot = HealthProbeSnapshot(reachable = false, latencyMs = null, detail = "timeout"),
            autoHealEnabled = true,
            failureThreshold = 2,
            userWantsProxyEnabled = true,
            isOnTargetNetwork = true,
        )
        assertEquals(SelfHealStateMachine.Action.NONE, fail3)
        assertEquals(SelfHealStateMachine.Phase.AUTO_PAUSED, sm.phase)

        // Mac returns online -> RESTORE_PROXY
        val recovered = sm.recordProbe(
            snapshot = HealthProbeSnapshot(reachable = true, latencyMs = 4, detail = "ok"),
            autoHealEnabled = true,
            failureThreshold = 2,
            userWantsProxyEnabled = true,
            isOnTargetNetwork = true,
        )
        assertEquals(SelfHealStateMachine.Action.RESTORE_PROXY, recovered)
        assertEquals(SelfHealStateMachine.Phase.HEALTHY, sm.phase)

        // Leaving Wi-Fi clears applied proxy immediately
        val departApplied = sm.recordNetworkDeparted(proxyCurrentlyApplied = true)
        assertEquals(SelfHealStateMachine.Action.PAUSE_PROXY, departApplied)
        assertEquals(SelfHealStateMachine.Phase.IDLE, sm.phase)

        val departAlreadyCleared = sm.recordNetworkDeparted(proxyCurrentlyApplied = false)
        assertEquals(SelfHealStateMachine.Action.NONE, departAlreadyCleared)
    }

    @Test
    fun proxySpecFormatsGlobalSettingsAndRejectsShellInjection() {
        val profile = GatewayHostProfile(
            displayName = "Mac Studio",
            hostAddress = "192.168.1.50",
            httpProxyPort = 7890,
            excludedDomains = listOf("local", "lan", "home.arpa"),
        )
        val spec = ProxySpec.fromProfile(profile).getOrThrow()
        assertEquals("192.168.1.50:7890", spec.globalHttpProxyValue)
        assertEquals(
            listOf("settings", "put", "global", "http_proxy", "192.168.1.50:7890"),
            ProxySpec.shizukuApplyProxyArgs(spec),
        )
        assertEquals(
            listOf("settings", "put", "global", "http_proxy", ":0"),
            ProxySpec.shizukuClearProxyArgs(),
        )
        assertEquals(
            listOf("pm", "grant", "network.shirabe.linker", "android.permission.WRITE_SECURE_SETTINGS"),
            ProxySpec.shizukuSelfGrantArgs(),
        )
        assertTrue(spec.exclusionListCsv.contains("localhost"))
        assertTrue(spec.exclusionListCsv.contains("home.arpa"))
        assertTrue(spec.exclusionListCsv.contains(".home.arpa"))

        // IPv6 host formatting
        val ipv6Spec = ProxySpec.fromProfile(profile.copy(hostAddress = "fd00::50")).getOrThrow()
        assertEquals("[fd00::50]:7890", ipv6Spec.globalHttpProxyValue)

        // Shell metacharacters must be rejected
        assertTrue(ProxySpec.fromProfile(profile.copy(hostAddress = "192.168.1.50; rm -rf /")).isFailure)
        assertTrue(ProxySpec.fromProfile(profile.copy(hostAddress = "192.168.1.50`id`")).isFailure)
        assertTrue(ProxySpec.fromProfile(profile.copy(httpProxyPort = 0)).isFailure)
        assertTrue(ProxySpec.fromProfile(profile.copy(httpProxyPort = 70000)).isFailure)

        // Active vs cleared proxy readback interpretation
        assertFalse(ProxySpec.isProxyActiveValue(null))
        assertFalse(ProxySpec.isProxyActiveValue(""))
        assertFalse(ProxySpec.isProxyActiveValue(":0"))
        assertFalse(ProxySpec.isProxyActiveValue("null"))
        assertTrue(ProxySpec.isProxyActiveValue("192.168.1.50:7890"))
    }

    @Test
    fun privilegeBackendSelectionFollowsPreferenceDeterministically() {
        assertEquals(
            ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS,
            AndroidSystemProxyController.selectBackend(ProxyBackendPreference.AUTO, directGranted = true, shizukuGranted = true),
        )
        assertEquals(
            ActivePrivilegeBackend.SHIZUKU,
            AndroidSystemProxyController.selectBackend(ProxyBackendPreference.AUTO, directGranted = false, shizukuGranted = true),
        )
        assertEquals(
            ActivePrivilegeBackend.NONE,
            AndroidSystemProxyController.selectBackend(ProxyBackendPreference.AUTO, directGranted = false, shizukuGranted = false),
        )
        assertEquals(
            ActivePrivilegeBackend.NONE,
            AndroidSystemProxyController.selectBackend(ProxyBackendPreference.DIRECT_SECURE_SETTINGS, directGranted = false, shizukuGranted = true),
        )
        assertEquals(
            ActivePrivilegeBackend.SHIZUKU,
            AndroidSystemProxyController.selectBackend(ProxyBackendPreference.SHIZUKU, directGranted = true, shizukuGranted = true),
        )
    }

    @Test
    fun ssidMatchingHandlesEmptyListAndOsHiddenSsidGracefully() {
        val anyWifiHost = GatewayHostProfile(hostAddress = "192.168.1.50", targetSsids = emptyList())
        assertTrue(anyWifiHost.matchesWifiSsid(null))
        assertTrue(anyWifiHost.matchesWifiSsid("CoffeeShop"))

        val scopedHost = GatewayHostProfile(hostAddress = "192.168.1.50", targetSsids = listOf("Home-5G", "Studio"))
        assertTrue(scopedHost.matchesWifiSsid("Home-5G"))
        assertFalse(scopedHost.matchesWifiSsid("CoffeeShop"))
        assertFalse(scopedHost.matchesWifiSsid(null))

        assertNull(GatewayHealthProber.sanitizeSsid("<unknown ssid>"))
        assertNull(GatewayHealthProber.sanitizeSsid("\"<unknown ssid>\""))
        assertNull(GatewayHealthProber.sanitizeSsid("  "))
        assertEquals("Home-5G", GatewayHealthProber.sanitizeSsid("\"Home-5G\""))
    }

    @Test
    fun pacGeneratorEmitsDirectFallbackAndPrivateSubnets() {
        val pac = PacScriptGenerator.generatePacScript("192.168.1.50", 7890)
        assertTrue(pac.contains("PROXY 192.168.1.50:7890; DIRECT"))
        assertTrue(pac.contains("isInNet(host, \"192.168.0.0\""))
        assertTrue(pac.contains("dnsDomainIs(host, \"home.arpa\")"))
    }
}
