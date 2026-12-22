package network.shirabe.linker.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.shirabe.linker.core.CompanionHeartbeatPolicy
import network.shirabe.linker.core.CompanionHeartbeatReason
import network.shirabe.linker.core.CompanionHeartbeatTrigger
import network.shirabe.linker.core.CompanionRelayBootstrapDto
import network.shirabe.linker.core.RelayLease
import network.shirabe.linker.core.RelayLeaseStore
import network.shirabe.linker.core.SelfRegisterCompanionDeviceRequestDto
import network.shirabe.linker.core.SelfRegisterCompanionDeviceResponseDto
import network.shirabe.linker.net.ActiveKirikaSession
import network.shirabe.linker.net.KirikaRpcClient
import network.shirabe.linker.net.KirikaRpcException
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** When a registration asks Core for a new relay token, and when it must not. */
@OptIn(ExperimentalCoroutinesApi::class)
class CompanionRegistrarTest {
    private val store = MemoryStore()

    @Test
    fun registrationsReuseTheTokenUntilADayBeforeItExpires() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)

        val first = registrar.register(HOST, CLIENT, core)
        assertTrue(first.issuedToken)
        repeat(20) {
            val again = registrar.register(HOST, CLIENT, core)
            assertFalse(again.issuedToken)
            assertEquals(first.lease, again.lease)
            assertTrue(again.snapshot.masqueAvailable)
            assertEquals(core.now + WEEK, again.snapshot.relayTokenExpiresUnixSecs)
        }
        assertEquals(listOf(true) + List(20) { false }, core.requests)

        core.now += WEEK - DAY - 1
        assertFalse(registrar.register(HOST, CLIENT, core).issuedToken)
        core.now += 1
        val renewed = registrar.register(HOST, CLIENT, core)
        assertTrue(renewed.issuedToken)
        assertNotEquals(first.lease?.token, renewed.lease?.token)
        assertEquals(2, core.issued)
        // It went straight for a new one instead of asking about the old one first.
        assertEquals(listOf(false, true), core.requests.takeLast(2))
    }

    @Test
    fun aGrantThatEndsSoonDoesNotRenewOnEveryRegistration() = runTest {
        val core = FakeCore()
        core.grantEnds = core.now + 3_600
        val registrar = registrar(core)
        repeat(40) {
            registrar.register(HOST, CLIENT, core)
            core.now += 60
        }
        // Half the remaining life each time, not once per registration.
        assertEquals(2, core.issued)
    }

    @Test
    fun theHeartbeatRenewsWithTheLeaseAndNotEarlier() = runTest {
        val core = FakeCore()
        val snapshot = registrar(core).register(HOST, CLIENT, core).snapshot
        fun heartbeat(now: Long) = CompanionHeartbeatPolicy.evaluate(
            isOnWiFi = true, isHostReachable = true, hasPairedIdentity = true, currentWifiIpv4 = core.ip,
            currentSsid = null, lastReportedIpv4 = core.ip, lastReportedSsid = null, lastSyncAttemptUnixSecs = null,
            lastRegistration = snapshot, nowUnixSecs = now,
        )
        assertEquals(CompanionHeartbeatTrigger.Skip, heartbeat(core.now + WEEK - DAY - 1))
        assertEquals(
            CompanionHeartbeatTrigger.SyncNow(CompanionHeartbeatReason.PeriodicRefresh),
            heartbeat(core.now + WEEK - DAY),
        )
        assertNull(snapshot.withoutCachedRelayCredentials().relayTokenRenewUnixSecs)
    }

    @Test
    fun aCoreThatLostTheTokenIsAskedForANewOneInTheSameRegistration() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        val first = registrar.register(HOST, CLIENT, core)
        repeat(3) {
            core.restart()
            assertTrue(registrar.register(HOST, CLIENT, core).issuedToken)
            assertFalse(registrar.register(HOST, CLIENT, core).issuedToken)
        }
        assertEquals(listOf(true) + List(3) { listOf(false, true, false) }.flatten(), core.requests)
        assertNotEquals(first.lease?.token, store.lease?.token)
        assertEquals(core.current, store.lease?.token)
    }

    @Test
    fun anOlderCoreThatDoesNotSayIsAskedOnlyOnce() = runTest {
        val core = FakeCore(reportsToken = false)
        val registrar = registrar(core)
        repeat(50) {
            // Its answer has no bootstrap. The token that is kept still counts as available.
            assertTrue(registrar.register(HOST, CLIENT, core).snapshot.masqueAvailable)
        }
        assertEquals(2, core.issued)

        // A new process knows it too.
        assertFalse(registrar(core).register(HOST, CLIENT, core).issuedToken)

        // This Core drops a token when the address changes. That it does tell.
        core.ip = "192.168.1.90"
        core.current = null
        repeat(5) { registrar.register(HOST, CLIENT, core) }
        assertEquals(3, core.issued)

        // The proxy port stopped answering. Only a new token comes with the current one.
        registrar.suspectBootstrap(HOST)
        repeat(5) { registrar.register(HOST, CLIENT, core) }
        assertEquals(4, core.issued)
    }

    @Test
    fun theTokenIsClearedOnceCoreHasNoneToOfferEvenIfAsked() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        registrar.register(HOST, CLIENT, core)

        // Core has no relay to offer now: asked about the token, then for a new one, both in vain.
        core.relayReady = false
        val none = registrar.register(HOST, CLIENT, core)
        assertNull(none.lease)
        assertFalse(none.snapshot.masqueAvailable)
        assertNull(none.snapshot.relayTokenExpiresUnixSecs)
        assertNull(store.lease)
        // The proxy settings are still there.
        assertEquals(7890, none.response.relayBootstrap?.validHttpProxyPort)

        core.relayReady = true
        assertTrue(registrar.register(HOST, CLIENT, core).issuedToken)
        assertEquals(listOf(true, false, true, true), core.requests)
    }

    @Test
    fun aRejectionEndsTheTokenAndTheRetryAsksForANewOne() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        registrar.register(HOST, CLIENT, core)

        core.failures += KirikaRpcException.Unauthorized("session expired")
        assertTrue(registrar.register(HOST, CLIENT, core).issuedToken)
        assertEquals(1, core.droppedSessions)
        assertEquals(listOf(true, false, true), core.requests)

        core.failures += KirikaRpcException.HttpStatus(403, "permission_denied")
        expect<KirikaRpcException.HttpStatus> { registrar.register(HOST, CLIENT, core) }
        assertNull(store.lease)

        // Any other failure says nothing about the token.
        registrar.register(HOST, CLIENT, core)
        val kept = store.lease
        for (failure in listOf(IOException("unreachable"), KirikaRpcException.HttpStatus(500, ""))) {
            core.failures += failure
            expect<Exception> { registrar.register(HOST, CLIENT, core) }
            assertEquals(kept, store.lease)
        }
        core.failures += KirikaRpcException.RateLimited(1)
        assertFalse(registrar.register(HOST, CLIENT, core).issuedToken)
    }

    @Test
    fun aBurstOfNetworkChangesRegistersTwiceAndIssuesNothing() = runTest {
        val core = FakeCore(answerMs = 200)
        val registrar = registrar(core)
        registrar.register(HOST, CLIENT, core)
        advanceTimeBy(CompanionRegistrar.COOLDOWN_MS)
        core.requests.clear()

        // Every change cancels the link before it and starts the next one.
        var link: Job? = null
        val done = mutableListOf<Int>()
        repeat(40) { i ->
            link?.cancel()
            link = launch {
                registrar.register(HOST, CLIENT, core)
                done += i
            }
            advanceTimeBy(50)
        }
        advanceUntilIdle()
        assertEquals(listOf(39), done)
        assertEquals(listOf(false, false), core.requests)
        assertEquals(1, core.issued)
    }

    @Test
    fun registrationsNeverOverlapAndKeepTheirDistance() = runTest {
        val core = FakeCore(answerMs = 5_000)
        val registrar = registrar(core)
        val all = List(4) { async { registrar.register(HOST, CLIENT, core) } }
        advanceUntilIdle()
        assertEquals(1, core.mostAtOnce)
        assertEquals(listOf(0L, 5_000L, 10_000L, 15_000L), core.startedAt)
        // The ones that waited found the token of the first.
        assertEquals(1, all.count { it.await().issuedToken })

        core.startedAt.clear()
        core.answerMs = 0
        val start = currentTime
        repeat(3) { registrar.register(HOST, CLIENT, core) }
        assertEquals(listOf(start, start + 3_000, start + 6_000), core.startedAt)

        // Another pairing does not have to wait.
        val before = currentTime
        registrar.register("other-host", "other-client", core)
        assertEquals(before, currentTime)
    }

    @Test
    fun aTokenThatCoreIssuesWhileTheNetworkChangesIsKept() = runTest {
        val core = FakeCore(answerMs = 1_000)
        val registrar = registrar(core)
        val old = launch { registrar.register(HOST, CLIENT, core) }
        advanceTimeBy(500)
        old.cancel()
        val next = async { registrar.register(HOST, CLIENT, core) }
        advanceUntilIdle()

        assertTrue(old.isCancelled)
        assertEquals(core.current, store.lease?.token)
        assertFalse(next.await().issuedToken)
        assertEquals(core.current, next.await().lease?.token)
        assertEquals(listOf(true, false), core.requests)
        assertEquals(1, core.issued)
    }

    @Test
    fun aChangeBeforeTheRequestForATokenDoesNotSendIt() = runTest {
        val core = FakeCore(answerMs = 1_000)
        val registrar = registrar(core)
        registrar.register(HOST, CLIENT, core)
        core.restart()
        val asking = launch { registrar.register(HOST, CLIENT, core) }
        // The first one took a second of the cooldown. Core is now answering about the old token.
        advanceTimeBy(CompanionRegistrar.COOLDOWN_MS - 500)
        assertEquals(listOf(true, false), core.requests)
        asking.cancel()
        advanceUntilIdle()
        assertEquals(listOf(true, false), core.requests)
        assertEquals(1, core.issued)
    }

    @Test
    fun aTokenWhoseAnswerGotLostIsReplacedAlthoughCoreConfirmsOne() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        registrar.register(HOST, CLIENT, core)
        core.now += WEEK - DAY
        core.loseNextAnswer = true
        expect<IOException> { registrar.register(HOST, CLIENT, core) }

        // Core holds a token, but not the one this phone had.
        assertNull(store.lease)
        assertTrue(registrar.register(HOST, CLIENT, core).issuedToken)
        assertEquals(core.current, store.lease?.token)
    }

    @Test
    fun aNewPairingNeverUsesTheTokenOfTheOldOne() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        registrar.register(HOST, CLIENT, core)
        assertTrue(registrar.register(HOST, "new-client", core).issuedToken)
        assertEquals("new-client", store.lease?.clientId)

        // The user removes the entry while Core is still answering.
        registrar.forget(HOST)
        val removed = launch { registrar.register(HOST, "new-client", core) }
        core.gate = CompletableDeferred()
        advanceTimeBy(CompanionRegistrar.COOLDOWN_MS)
        runCurrent()
        core.paired = false
        core.gate?.complete(Unit)
        removed.join()
        assertNull(store.lease)
    }

    @Test
    fun aNewConfigurationGenerationEndsTheToken() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        assertFalse(registrar.observeGeneration(HOST, previous = null, current = 4))
        registrar.register(HOST, CLIENT, core)

        assertFalse(registrar.observeGeneration(HOST, previous = null, current = 4))
        assertFalse(registrar.observeGeneration(HOST, previous = 4, current = 4))
        assertFalse(registrar.register(HOST, CLIENT, core).issuedToken)
        // It also counts if it changed while the phone was away and has seen no status since.
        assertTrue(registrar.observeGeneration(HOST, previous = null, current = 5))
        assertTrue(registrar.register(HOST, CLIENT, core).issuedToken)
        // This token has not seen a status yet, but the link has.
        assertTrue(registrar.observeGeneration(HOST, previous = 5, current = 6))
        assertNull(store.lease)
    }

    @Test
    fun theTransportIsSetUpAgainForEveryNewTokenAndNotForAKeptOne() = runTest {
        val core = FakeCore()
        val registrar = registrar(core)
        val active = "192.168.1.2:7890"
        assertTrue(registrar.register(HOST, CLIENT, core).mustReloadTransport(active, active))
        val kept = registrar.register(HOST, CLIENT, core)
        assertFalse(kept.mustReloadTransport(active, active))
        assertTrue(kept.mustReloadTransport(null, active))
        assertTrue(kept.mustReloadTransport(active, "192.168.1.2:7891"))
        core.restart()
        val replaced = registrar.register(HOST, CLIENT, core)
        assertTrue(replaced.mustReloadTransport(active, active))
        // The old token is in the store no more by the time the transport is set up.
        assertEquals(replaced.lease, store.lease)
        assertFalse(replaced.lease.toString().contains(core.current!!))
    }

    /** The same rules through the real client, so that the JSON on the wire is the one Core reads and sends. */
    @Test
    fun theWireFormatMatchesCore() = runBlocking {
        val expires = System.currentTimeMillis() / 1000L + WEEK
        fun answer(relay: String) = MockResponse().setBody(
            """{"deviceId":"companion:c","observedPeerIp":"192.168.1.88","registeredInDevices":true,"relayBootstrap":$relay}""",
        )
        MockWebServer().use { server ->
            server.enqueue(answer("""{"masqueAvailable":true,"relayBearerToken":"t1","relayTokenExpiresUnixSecs":"$expires","httpProxyPort":7890}"""))
            server.enqueue(answer("""{"masqueAvailable":true,"relayTokenExpiresUnixSecs":"$expires","httpProxyPort":7891}"""))
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(answer("""{"masqueAvailable":true,"relayBearerToken":"t2","relayTokenExpiresUnixSecs":"$expires"}"""))
            // A restarted Core leaves out what is false, zero or empty.
            server.enqueue(answer("""{"httpProxyPort":7890}"""))
            server.enqueue(answer("""{"masqueAvailable":true,"relayBearerToken":"t3","relayTokenExpiresUnixSecs":"$expires"}"""))

            val rpc = KirikaRpcClient(clientFactory = { OkHttpClient() })
            val link = object : RegistrationLink {
                override suspend fun session() = SESSION
                override fun dropSession() = Unit
                override fun stillPaired() = true
                override suspend fun send(session: ActiveKirikaSession, requestRelayBootstrap: Boolean) =
                    rpc.selfRegisterCompanionDevice(
                        server.url("/").toString(), null, session,
                        SelfRegisterCompanionDeviceRequestDto("Pixel", "Pixel", "16", "0.1.1", "", "192.168.1.88")
                            .copy(requestRelayBootstrap = requestRelayBootstrap),
                    )
            }
            var elapsed = 0L
            val registrar = CompanionRegistrar(store, elapsedMs = { elapsed })
            val tokens = List(4) {
                elapsed += CompanionRegistrar.COOLDOWN_MS
                registrar.register(HOST, CLIENT, link).also { r ->
                    if (it == 1) assertEquals(7891, r.response.relayBootstrap?.validHttpProxyPort)
                }.lease?.token
            }
            assertEquals(listOf("t1", "t1", "t2", "t3"), tokens)
            val asked = List(server.requestCount) {
                Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
                    .getValue("requestRelayBootstrap").jsonPrimitive.boolean
            }
            assertEquals(listOf(true, false, false, true, false, true), asked)
        }
    }

    private fun TestScope.registrar(core: FakeCore): CompanionRegistrar {
        core.clock = { currentTime }
        return CompanionRegistrar(store, elapsedMs = { currentTime }, unixSecs = { core.now })
    }

    private suspend inline fun <reified E : Exception> expect(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            if (e !is E) throw e
            return
        }
        fail("Expected ${E::class.simpleName}")
    }

    private class MemoryStore : RelayLeaseStore {
        private val leases = mutableMapOf<String, String>()
        val lease get() = read(HOST)

        // Through JSON, as in the vault.
        override fun read(hostId: String): RelayLease? = leases[hostId]?.let { Json.decodeFromString<RelayLease>(it) }
        override fun write(hostId: String, lease: RelayLease) {
            leases[hostId] = Json.encodeToString(RelayLease.serializer(), lease)
        }
        override fun delete(hostId: String) {
            leases.remove(hostId)
        }
    }

    /** Core's side of `SelfRegisterCompanionDevice`: one token at a time, in memory only. */
    private class FakeCore(
        /** `false` for a Core that sends a bootstrap only if asked for a token. */
        private val reportsToken: Boolean = true,
        var answerMs: Long = 0,
    ) : RegistrationLink {
        var clock: () -> Long = { 0 }
        var now = 1_800_000_000L
        var grantEnds = Long.MAX_VALUE
        var ip = "192.168.1.88"
        var relayReady = true
        var paired = true
        var loseNextAnswer = false
        var gate: CompletableDeferred<Unit>? = null
        val failures = ArrayDeque<Exception>()

        var current: String? = null
        private var expires = 0L
        var issued = 0
        var droppedSessions = 0
        val requests = mutableListOf<Boolean>()
        val startedAt = mutableListOf<Long>()
        private var active = 0
        var mostAtOnce = 0

        fun restart() {
            current = null
        }

        override suspend fun session() = SESSION
        override fun dropSession() {
            droppedSessions++
        }
        override fun stillPaired() = paired

        override suspend fun send(
            session: ActiveKirikaSession,
            requestRelayBootstrap: Boolean,
        ): SelfRegisterCompanionDeviceResponseDto {
            requests += requestRelayBootstrap
            startedAt += clock()
            mostAtOnce = maxOf(mostAtOnce, ++active)
            try {
                failures.removeFirstOrNull()?.let { throw it }
                var token: String? = null
                if (requestRelayBootstrap && relayReady) {
                    token = "token-${++issued}"
                    current = token
                    expires = minOf(grantEnds, now + WEEK)
                }
                delay(answerMs)
                gate?.await()
                if (loseNextAnswer) {
                    loseNextAnswer = false
                    throw IOException("connection reset")
                }
                val held = relayReady && current != null
                return SelfRegisterCompanionDeviceResponseDto(
                    deviceId = "companion:$CLIENT", observedPeerIp = ip, observedPeerMac = "02:00:00:00:00:01",
                    registeredInDevices = true, updatedUnixSecs = now,
                    relayBootstrap = CompanionRelayBootstrapDto(
                        masqueAvailable = held, relayBearerToken = token,
                        relayTokenExpiresUnixSecs = if (held) expires else 0L, httpProxyPort = 7890,
                    ).takeIf { reportsToken || requestRelayBootstrap },
                )
            } finally {
                active--
            }
        }
    }

    private companion object {
        const val HOST = "host"
        const val CLIENT = "client"
        const val DAY = 86_400L
        const val WEEK = 7 * DAY
        val SESSION = ActiveKirikaSession("c".repeat(64), ByteArray(32), Long.MAX_VALUE, 0)
    }
}
