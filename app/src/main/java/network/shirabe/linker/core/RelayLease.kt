package network.shirabe.linker.core

import kotlinx.serialization.Serializable

/**
 * A relay bearer token with what is needed to tell whether Core still accepts it. Both are one
 * vault entry, so they cannot drift apart.
 */
@Serializable
data class RelayLease(
    val token: String,
    /** The pairing it was issued to. Every new pairing has a new ID. */
    val clientId: String,
    /** Core time, like [expiresUnixSecs]. */
    val issuedUnixSecs: Long,
    val expiresUnixSecs: Long,
    /** Core binds the token to the address and MAC it saw. */
    val peerIp: String = "",
    val peerMac: String = "",
    /** Gateway configuration the token belongs to, once a signed status has told it. */
    val generation: Long? = null,
    /** It replaced a token that an older Core did not vouch for. See [mustReplaceAfter]. */
    val reissued: Boolean = false,
) {
    /** A day ahead. A grant that ends sooner shortens the token, and then half its life is left. */
    val renewAtUnixSecs: Long
        get() = expiresUnixSecs - minOf(RENEW_LEAD_SECONDS, (expiresUnixSecs - issuedUnixSecs).coerceAtLeast(0L) / 2)

    /**
     * Whether Core has lost this token, going by its answer to a registration that asked for none.
     *
     * An older Core leaves the bootstrap out of that answer, so it cannot be told apart from one that
     * restarted. The token is then replaced once. The replacement stays until something else speaks
     * against it, otherwise every registration would replace it again.
     */
    fun mustReplaceAfter(answer: SelfRegisterCompanionDeviceResponseDto): Boolean {
        val bootstrap = answer.relayBootstrap ?: return !reissued || hasMoved(answer)
        return bootstrap.masqueAvailable != true || (bootstrap.relayTokenExpiresUnixSecs ?: 0L) <= 0L
    }

    /** This lease as Core just confirmed it. */
    fun confirmedBy(answer: SelfRegisterCompanionDeviceResponseDto): RelayLease {
        val expires = answer.relayBootstrap?.relayTokenExpiresUnixSecs ?: return this
        return copy(expiresUnixSecs = expires, reissued = false)
    }

    private fun hasMoved(answer: SelfRegisterCompanionDeviceResponseDto): Boolean =
        answer.observedPeerIp.orEmpty() != peerIp || !answer.observedPeerMac.orEmpty().equals(peerMac, ignoreCase = true)

    /** Never put the token into a log or an error message. */
    override fun toString(): String = "RelayLease(clientId=$clientId, expiresUnixSecs=$expiresUnixSecs)"

    companion object {
        const val RENEW_LEAD_SECONDS: Long = 24L * 60L * 60L

        /** The token in the answer to a registration that asked for one, or `null` if Core has no relay to offer. */
        fun issuedBy(
            answer: SelfRegisterCompanionDeviceResponseDto,
            clientId: String,
            nowUnixSecs: Long,
            reissued: Boolean,
        ): RelayLease? {
            val bootstrap = answer.relayBootstrap?.takeIf { it.masqueAvailable == true } ?: return null
            return RelayLease(
                token = bootstrap.relayBearerToken?.trim()?.ifEmpty { null } ?: return null,
                clientId = clientId,
                issuedUnixSecs = nowUnixSecs,
                expiresUnixSecs = bootstrap.relayTokenExpiresUnixSecs ?: 0L,
                peerIp = answer.observedPeerIp.orEmpty(),
                peerMac = answer.observedPeerMac.orEmpty(),
                reissued = reissued,
            )
        }
    }
}

/** Keeps at most one lease per gateway entry. */
interface RelayLeaseStore {
    fun read(hostId: String): RelayLease?
    fun write(hostId: String, lease: RelayLease)
    fun delete(hostId: String)
}
