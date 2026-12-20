package network.shirabe.linker.core

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanMembershipPolicyTest {
    private fun evaluate(
        wifi: Boolean = true,
        ssid: String? = "Home",
        ip: String = "192.168.9.48",
        prefix: Int? = 24,
        ssids: List<String> = listOf("Home", "Home-5"),
        host: String = "192.168.9.3",
        registered: String? = "192.168.9.0/24",
        matched: Boolean? = true,
    ) = LanMembershipPolicy.evaluate(wifi, ssid, ip, prefix, ssids, host, registered, matched)

    @Test
    fun departureWinsOverPreviouslyVerifiedGatewayEvenOnOverlappingNetworks() {
        assertEquals(LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.NO_WIFI), evaluate(wifi = false))
        for (ssid in listOf("home", "Cafe", "Home-Guest")) {
            assertEquals(LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.DIFFERENT_SSID), evaluate(ssid = ssid))
        }
        for (result in listOf(evaluate(ip = "192.168.10.48"), evaluate(prefix = 23),
            evaluate(registered = "invalid"), evaluate(ssid = null, ip = "10.0.0.4"))) {
            assertEquals(LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.DIFFERENT_SUBNET), result)
        }
    }

    @Test
    fun sameSubnetRequiresFreshIdentityAndRejectsForeignGateway() {
        for (ssid in listOf("Home", "Home-5", null, "<unknown ssid>")) {
            assertEquals(LanMembership.VERIFY_GATEWAY, evaluate(ssid = ssid, matched = null))
            assertEquals(LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.UNVERIFIED_GATEWAY),
                evaluate(ssid = ssid, matched = false))
            assertEquals(LanMembership.IN_REGISTERED_LAN, evaluate(ssid = ssid, ip = "192.168.9.101"))
        }
        assertEquals(LanMembership.VERIFY_GATEWAY, evaluate(ssids = emptyList(), matched = null))
        assertEquals(LanMembership.VERIFY_GATEWAY, evaluate(ip = ""))
        assertEquals(LanMembership.VERIFY_GATEWAY, evaluate(prefix = null))
        assertEquals(LanMembership.IN_REGISTERED_LAN, evaluate(host = "gateway.local"))
    }

    @Test
    fun legacyProfilesUseGatewaySubnetUntilRegistrationAndRoundTripNewCidr() {
        val old = Json.decodeFromString<GatewayHostProfile>("""{"hostAddress":"192.168.9.3"}""")
        assertNull(old.registeredLanCidr)
        assertEquals(LanMembership.VERIFY_GATEWAY,
            evaluate(registered = null, host = old.sanitizedHost, matched = null))
        assertEquals(LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.DIFFERENT_SUBNET),
            evaluate(registered = null, ip = "10.0.0.9"))
        val fresh = old.copy(registeredLanCidr = LanMembershipPolicy.subnet("192.168.9.48", 24))
        assertEquals("192.168.9.0/24", fresh.registeredLanCidr)
        assertEquals(fresh, Json.decodeFromString<GatewayHostProfile>(Json.encodeToString(fresh)))
    }

    @Test
    fun prefixBoundariesUseNetworkBitsNotTextPrefixes() {
        assertEquals("172.31.240.0/20", LanMembershipPolicy.subnet("172.31.250.1", 20))
        assertEquals("192.168.9.128/25", LanMembershipPolicy.subnet("192.168.9.129", 25))
        assertEquals("10.0.0.3/32", LanMembershipPolicy.subnet("10.0.0.3", 32))
        for (bad in listOf("1.2.3", "1.2.3.256", "1.2.3.-1", "1.2.3.04", "::1", "gw.local")) {
            assertNull(LanMembershipPolicy.subnet(bad, 24))
        }
        for (prefix in listOf(null, 0, -1, 33)) assertNull(LanMembershipPolicy.subnet("192.168.1.1", prefix))
    }
}
