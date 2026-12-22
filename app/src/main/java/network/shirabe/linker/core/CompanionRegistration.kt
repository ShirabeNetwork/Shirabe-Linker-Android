package network.shirabe.linker.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Proto3 JSON accepts `int64` as either a canonical decimal string (`"1797600123"`)
 * or a JSON integer (`1797600123`).
 */
object FlexibleProtoInt64Serializer : KSerializer<Long> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("FlexibleProtoInt64", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Long) {
        encoder.encodeString(value.toString())
    }

    override fun deserialize(decoder: Decoder): Long {
        if (decoder is JsonDecoder) {
            val elem = decoder.decodeJsonElement()
            if (elem is JsonPrimitive) {
                elem.longOrNull?.let { return it }
                elem.content.toLongOrNull()?.let { return it }
            }
            throw IllegalArgumentException("Expected proto3 int64 string or integer, got: $elem")
        }
        return decoder.decodeString().toLong()
    }
}

/**
 * Persisted pairing credentials metadata (non-secret metadata; private P-256 key lives
 * encrypted in Android Keystore vault).
 */
@Serializable
data class PairedCompanionIdentity(
    val clientId: String,
    val coreInstanceIdHex: String,
    val coreIdentityPubHex: String,
    val registrationTier: Int, // 2 = LAN HTTPS, 1 = Plain HTTP
    val pairingGeneration: Long = 1L,
    val vaultPrivateKeyId: String,
)

/** Core-authoritative device registration state returned by `NetworkService/SelfRegisterCompanionDevice`. */
@Serializable
data class RegisteredDeviceSnapshot(
    val deviceId: String,
    val observedPeerIp: String,
    val observedPeerMac: String,
    val registeredInDevices: Boolean,
    val managedInDhcp: Boolean,
    val updatedUnixSecs: Long,
    val masqueAvailable: Boolean,
    val relayTokenExpiresUnixSecs: Long? = null,
    val eventsPath: String? = null,
    /** See [RelayLease.renewAtUnixSecs]. */
    val relayTokenRenewUnixSecs: Long? = null,
) {
    /** Relative LAN HTTPS SSE path (defaults to `/api/v1/companion/events`). */
    val effectiveEventsPath: String
        get() = sanitizeCompanionEventsPath(eventsPath)

    /**
     * Returns `true` when the relay bearer token is due for renewal ([relayTokenRenewUnixSecs], or
     * [relayTokenLeadSeconds] before expiry if that is unknown), or when there is no token and the
     * registration metadata is older than [fallbackRegistrationAgeSeconds].
     */
    fun needsRefresh(
        nowUnixSecs: Long,
        relayTokenLeadSeconds: Long = 60L,
        fallbackRegistrationAgeSeconds: Long = 180L,
    ): Boolean {
        val exp = relayTokenExpiresUnixSecs
        if (masqueAvailable && exp != null && exp > 0L) {
            return nowUnixSecs >= (relayTokenRenewUnixSecs ?: (exp - relayTokenLeadSeconds))
        }
        return kotlin.math.abs(nowUnixSecs - updatedUnixSecs) > fallbackRegistrationAgeSeconds
    }

    /** Returns a copy with cached relay availability & token expiry cleared. */
    fun withoutCachedRelayCredentials(): RegisteredDeviceSnapshot = copy(
        masqueAvailable = false,
        relayTokenExpiresUnixSecs = null,
        relayTokenRenewUnixSecs = null,
    )
}

/** Request payload for Connect-JSON `POST /kirika.control.v1.NetworkService/SelfRegisterCompanionDevice`. */
@Serializable
data class SelfRegisterCompanionDeviceRequestDto(
    val deviceName: String,
    val deviceModel: String,
    val osVersion: String,
    val appVersion: String,
    val currentSsid: String,
    val reportedLanIpv4: String,
    val wantsDhcpRegistration: Boolean = true,
    /** Makes Core issue a relay token, which retires the previous one. See [RelayLease]. */
    val requestRelayBootstrap: Boolean = false,
    val deviceKind: String? = null,
    val modelIdentifier: String? = null,
    val osName: String? = null,
    val cpuArch: String? = null,
    val chipName: String? = null,
)

/** Companion relay bootstrap configuration returned by Kirika Core during self-registration. */
@Serializable
data class CompanionRelayBootstrapDto(
    val masqueAvailable: Boolean? = null,
    val http2RelayUrl: String? = null,
    val http3RelayUrl: String? = null,
    val dohUrl: String? = null,
    val rawPublicKeySpkiB64: String? = null,
    val relayBearerToken: String? = null,
    @Serializable(with = FlexibleProtoInt64Serializer::class)
    val relayTokenExpiresUnixSecs: Long? = null,
    val httpProxyPort: Int? = null,
    val excludedDomains: List<String>? = null,
) {
    val validHttpProxyPort: Int?
        get() = httpProxyPort?.takeIf { it in 1..65535 }
}

/** Response payload from Connect-JSON `POST /kirika.control.v1.NetworkService/SelfRegisterCompanionDevice`. */
@Serializable
data class SelfRegisterCompanionDeviceResponseDto(
    val deviceId: String? = null,
    val observedPeerIp: String? = null,
    val observedPeerMac: String? = null,
    val registeredInDevices: Boolean? = null,
    val managedInDhcp: Boolean? = null,
    @Serializable(with = FlexibleProtoInt64Serializer::class)
    val updatedUnixSecs: Long? = null,
    val relayBootstrap: CompanionRelayBootstrapDto? = null,
    val eventsPath: String? = null,
) {
    /** Relative LAN HTTPS SSE path (defaults to `/api/v1/companion/events`). */
    val effectiveEventsPath: String
        get() = sanitizeCompanionEventsPath(eventsPath)

    fun toSnapshot(): RegisteredDeviceSnapshot {
        val masqueOn = relayBootstrap?.masqueAvailable ?: false
        val exp = if (masqueOn) relayBootstrap?.relayTokenExpiresUnixSecs else null
        return RegisteredDeviceSnapshot(
            deviceId = deviceId.orEmpty(),
            observedPeerIp = observedPeerIp.orEmpty(),
            observedPeerMac = observedPeerMac.orEmpty(),
            registeredInDevices = registeredInDevices ?: false,
            managedInDhcp = managedInDhcp ?: false,
            updatedUnixSecs = updatedUnixSecs ?: 0L,
            masqueAvailable = masqueOn,
            relayTokenExpiresUnixSecs = exp?.takeIf { it > 0L },
            eventsPath = sanitizeOptionalEventsPath(eventsPath),
        )
    }
}

/** Validates an optional relative SSE events path from Core, returning `null` if invalid/blank. */
fun sanitizeOptionalEventsPath(raw: String?): String? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty() || !trimmed.startsWith('/')) return null
    if (trimmed.contains("://") || trimmed.contains('?') || trimmed.contains('#') || trimmed.contains("..")) {
        return null
    }
    if (trimmed.any { it.isWhitespace() || Character.isISOControl(it) }) return null
    return trimmed
}

/** Resolves the sanitized relative SSE events path, defaulting to [DEFAULT_COMPANION_EVENTS_PATH]. */
fun sanitizeCompanionEventsPath(raw: String?): String =
    sanitizeOptionalEventsPath(raw) ?: DEFAULT_COMPANION_EVENTS_PATH
