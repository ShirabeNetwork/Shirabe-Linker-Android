package network.shirabe.linker.core

enum class LanDepartureReason { NO_WIFI, DIFFERENT_SSID, DIFFERENT_SUBNET, UNVERIFIED_GATEWAY }

sealed interface LanMembership {
    data object IN_REGISTERED_LAN : LanMembership
    data object VERIFY_GATEWAY : LanMembership
    data class LEFT_REGISTERED_LAN(val reason: LanDepartureReason) : LanMembership
}

/** Pure IPv4 policy. Never resolve a name, or treat a matching private subnet as identity. */
object LanMembershipPolicy {
    private fun ipv4(value: String): UInt? {
        val parts = value.split('.')
        if (parts.size != 4) return null
        var address = 0u
        for (part in parts) {
            if (part.length !in 1..3 || part.any { it !in '0'..'9' }) return null
            val byte = part.toInt()
            if (byte > 255 || part != byte.toString()) return null
            address = (address shl 8) or byte.toUInt()
        }
        return address
    }

    fun subnet(address: String, prefixLength: Int?): String? {
        if (prefixLength == null || prefixLength !in 1..32) return null
        val ip = ipv4(address) ?: return null
        val network = ip and (UInt.MAX_VALUE shl (32 - prefixLength))
        return (3 downTo 0).joinToString(".", postfix = "/$prefixLength") {
            ((network shr (8 * it)) and 255u).toString()
        }
    }

    /**
     * null = untested on this link, false = verification failed. A positive mDNS hint can
     * only make a link eligible for verification. Applying a proxy always requires pinned RPC.
     */
    fun evaluate(
        isOnWifi: Boolean,
        currentSsid: String?,
        currentWifiIpv4: String,
        currentWifiPrefixLength: Int?,
        normalizedSsids: List<String>,
        sanitizedHost: String,
        registeredLanCidr: String?,
        gatewayMatchedByMdnsOrPin: Boolean?,
    ): LanMembership {
        if (!isOnWifi) return LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.NO_WIFI)
        val ssid = currentSsid?.trim()?.takeUnless { it.isEmpty() || it.equals("<unknown ssid>", true) }
        if (normalizedSsids.isNotEmpty() && ssid != null && ssid !in normalizedSsids) {
            return LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.DIFFERENT_SSID)
        }
        val current = subnet(currentWifiIpv4, currentWifiPrefixLength)
        val registered = if (!registeredLanCidr.isNullOrBlank()) {
            subnet(registeredLanCidr.substringBefore('/'), registeredLanCidr.substringAfter('/', "").toIntOrNull())
                ?: return LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.DIFFERENT_SUBNET)
        } else {
            // Legacy IPv4 profile, before its first authenticated registration.
            subnet(sanitizedHost, currentWifiPrefixLength)
        }
        if (registered != null && current != null && registered != current) {
            return LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.DIFFERENT_SUBNET)
        }
        if (gatewayMatchedByMdnsOrPin == false) {
            return LanMembership.LEFT_REGISTERED_LAN(LanDepartureReason.UNVERIFIED_GATEWAY)
        }
        if (current == null || gatewayMatchedByMdnsOrPin != true) return LanMembership.VERIFY_GATEWAY
        return LanMembership.IN_REGISTERED_LAN
    }
}
