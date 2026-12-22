package network.shirabe.linker.service

import android.os.SystemClock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import network.shirabe.linker.core.CompanionRateLimitPolicy
import network.shirabe.linker.core.RegisteredDeviceSnapshot
import network.shirabe.linker.core.RelayLease
import network.shirabe.linker.core.RelayLeaseStore
import network.shirabe.linker.core.SelfRegisterCompanionDeviceResponseDto
import network.shirabe.linker.net.ActiveKirikaSession
import network.shirabe.linker.net.KirikaRpcException
import java.util.concurrent.ConcurrentHashMap

/** What a registration needs from the network link it runs on. */
interface RegistrationLink {
    /** The open session, or a new one. */
    suspend fun session(): ActiveKirikaSession
    fun dropSession()
    suspend fun send(session: ActiveKirikaSession, requestRelayBootstrap: Boolean): SelfRegisterCompanionDeviceResponseDto

    /** `false` once the pairing was removed or replaced. */
    fun stillPaired(): Boolean
}

class CompanionRegistration(
    val response: SelfRegisterCompanionDeviceResponseDto,
    val lease: RelayLease?,
    /** Core issued a token with this answer. Whatever was set up with an earlier one is out of date. */
    val issuedToken: Boolean,
) {
    val snapshot: RegisteredDeviceSnapshot
        get() = response.toSnapshot().copy(
            masqueAvailable = lease != null,
            relayTokenExpiresUnixSecs = lease?.expiresUnixSecs,
            relayTokenRenewUnixSecs = lease?.renewAtUnixSecs,
        )

    /**
     * Whether to set up the running transport again. That is the system proxy: nothing on Android
     * presents the token itself. A new token comes with a new bootstrap, whose exclusion list the
     * two proxy addresses do not show.
     */
    fun mustReloadTransport(activeProxy: String?, wantedProxy: String?): Boolean =
        issuedToken || activeProxy != wantedProxy
}

/**
 * Registers this phone with Core and owns its relay token.
 *
 * Core retires the previous token whenever it issues one, so a registration asks for a token only
 * if there is none that still counts. Registrations of one pairing run one after another and start
 * at least [COOLDOWN_MS] apart, whatever link they belong to. A link that is gone gives up its place,
 * so of a burst of network changes only the last one is still there to register.
 */
class CompanionRegistrar(
    private val leases: RelayLeaseStore,
    private val elapsedMs: () -> Long = SystemClock::elapsedRealtime,
    private val unixSecs: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private class Turn {
        val lock = Mutex()
        var readyAtMs = 0L
    }

    private val turns = ConcurrentHashMap<String, Turn>()

    suspend fun register(hostId: String, clientId: String, link: RegistrationLink): CompanionRegistration {
        val turn = turns.computeIfAbsent(clientId) { Turn() }
        return turn.lock.withLock {
            delay(turn.readyAtMs - elapsedMs())
            turn.readyAtMs = elapsedMs() + COOLDOWN_MS
            registerWithRetry(hostId, clientId, link)
        }
    }

    private suspend fun registerWithRetry(hostId: String, clientId: String, link: RegistrationLink): CompanionRegistration {
        var refreshed = false
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return exchange(hostId, clientId, link, link.session())
            } catch (e: KirikaRpcException.Unauthorized) {
                link.dropSession()
                forget(hostId)
                if (refreshed) throw e
                refreshed = true
                delay(CompanionRateLimitPolicy.authRetryDelayMs(e.retryAfterSeconds))
            } catch (e: KirikaRpcException.RateLimited) {
                if (retries++ >= CompanionRateLimitPolicy.MAX_SYNC_RATE_LIMIT_RETRIES) throw e
                delay(CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(e.retryAfterSeconds))
            } catch (e: KirikaRpcException.HttpStatus) {
                if (e.code == 403) forget(hostId)
                throw e
            }
        }
    }

    private suspend fun exchange(
        hostId: String,
        clientId: String,
        link: RegistrationLink,
        session: ActiveKirikaSession,
    ): CompanionRegistration {
        val now = unixSecs() + session.clockOffsetSecs
        val lease = leases.read(hostId)?.takeIf { it.clientId == clientId && now < it.renewAtUnixSecs }
        if (lease != null) {
            val answer = link.send(session, requestRelayBootstrap = false)
            if (!lease.mustReplaceAfter(answer)) {
                // No lease comes back if it was withdrawn in the meantime.
                val kept = amend(hostId) { if (it.token == lease.token) it.confirmedBy(answer) else it }
                return CompanionRegistration(answer, kept, issuedToken = false)
            }
        }
        currentCoroutineContext().ensureActive()
        // Core retires the old token as it answers, so from here on this must run to its end even if
        // the network changes. Core also cannot tell which token the phone has. Drop the old one
        // first, or a lost answer would leave it here and Core would seem to confirm it.
        return withContext(NonCancellable) {
            forget(hostId)
            val answer = link.send(session, requestRelayBootstrap = true)
            val issued = RelayLease.issuedBy(answer, clientId, now, reissued = lease != null)
            if (issued != null) {
                synchronized(leases) { leases.write(hostId, issued) }
                if (!link.stillPaired()) forget(hostId)
            }
            CompanionRegistration(answer, issued, issuedToken = issued != null)
        }
    }

    /** Core has withdrawn the token or refused this phone. The next registration asks for a new one. */
    fun forget(hostId: String) = synchronized(leases) { leases.delete(hostId) }

    /**
     * The proxy port may have moved. An older Core tells the port only together with a token, so it
     * may be asked for one once more.
     */
    fun suspectBootstrap(hostId: String) {
        amend(hostId) { it.copy(reissued = false) }
    }

    /**
     * Takes the configuration generation from a signed status. A token never outlives the one it was
     * issued under. [previous] is the generation this link reported before, if any.
     *
     * @return `true` if that ended the stored token.
     */
    fun observeGeneration(hostId: String, previous: Long?, current: Long): Boolean = synchronized(leases) {
        val lease = leases.read(hostId) ?: return false
        val issuedUnder = lease.generation ?: previous ?: current
        if (issuedUnder != current) {
            leases.delete(hostId)
            return true
        }
        if (lease.generation == null) leases.write(hostId, lease.copy(generation = current))
        return false
    }

    private fun amend(hostId: String, change: (RelayLease) -> RelayLease): RelayLease? = synchronized(leases) {
        val before = leases.read(hostId) ?: return null
        change(before).also { if (it != before) leases.write(hostId, it) }
    }

    companion object {
        const val COOLDOWN_MS: Long = 3_000L
    }
}
