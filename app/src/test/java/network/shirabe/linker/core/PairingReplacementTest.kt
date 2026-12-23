package network.shirabe.linker.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.shirabe.linker.net.KirikaRpcClient
import network.shirabe.linker.net.KirikaRpcException
import network.shirabe.linker.proxy.ActivePrivilegeBackend
import network.shirabe.linker.service.GatewayUiState
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Ending the pairing that a new one replaces, and turning the proxy on after pairing. */
class PairingReplacementTest {
    @Test
    fun revokesItsOwnPairingWithTheKeyOfThatPairing() = runTest {
        val core = FakeCore()
        core.serve { origin, rpc ->
            rpc.revokeOwnPairing(origin, "ab".repeat(32), core.identity, core.clientKey.privateKeyRaw32)
        }
        assertEquals(
            listOf("CreateAuthChallenge", "VerifyAuthChallenge", "RevokeClient"),
            core.calls,
        )
        assertEquals("old-client", core.revokedClientId)
    }

    @Test
    fun reportsACoreThatRefusesOrNoLongerKnowsThePairing() = runTest {
        val older = FakeCore(refusal = MockResponse().setResponseCode(403).setBody("""{"code":"permission_denied"}"""))
        older.serve { origin, rpc ->
            try {
                rpc.revokeOwnPairing(origin, "ab".repeat(32), older.identity, older.clientKey.privateKeyRaw32)
                fail("Expected KirikaRpcException.HttpStatus")
            } catch (e: KirikaRpcException.HttpStatus) {
                assertEquals(403, e.code)
            }
        }
        // Another key cannot open a session for this pairing, so nothing is revoked.
        val core = FakeCore()
        core.serve { origin, rpc ->
            try {
                rpc.revokeOwnPairing(
                    origin, "ab".repeat(32), core.identity, KirikaCrypto.generateP256KeyPair().privateKeyRaw32,
                )
                fail("Expected KirikaRpcException.Unauthorized")
            } catch (_: KirikaRpcException.Unauthorized) {
                assertNull(core.revokedClientId)
            }
        }
    }

    @Test
    fun pairingAgainReusesTheEntryOfTheSameMac() {
        val unpaired = host("192.168.1.20", core = null)
        val moved = host("192.168.1.10", core = "aa")
        val other = host("Mac.local", core = "bb")
        val hosts = listOf(unpaired, moved, other)
        // The Mac got the address of another entry. Its own entry still wins.
        assertEquals(moved.id, hosts.entryFor("aa", "mac.local")?.id)
        assertEquals(unpaired.id, hosts.entryFor("cc", "192.168.1.20")?.id)
        assertEquals(other.id, hosts.entryFor("cc", "mac.local")?.id)
        assertNull(hosts.entryFor("cc", "192.168.1.99"))
    }

    @Test
    fun pairingTurnsTheProxyOnUnlessTheUserTurnedItOff() {
        val mac = host("192.168.1.10", core = "aa")
        val other = host("192.168.1.30", core = "bb")
        val on = GatewayUiState(hosts = listOf(mac, other), activeHostId = mac.id, userWantsProxyEnabled = true)

        val revoked = on.withPairingRevoked(mac.id)
        assertFalse(revoked.userWantsProxyEnabled)
        assertNull(revoked.hosts.first().pairedIdentity)
        assertEquals(other, revoked.hosts.last())

        // The first pairing, and one after a revocation, which is not the user's off.
        assertTrue(GatewayUiState().withProxyOnAfterPairing().userWantsProxyEnabled)
        assertFalse(revoked.userExplicitlyDisabledProxy)
        assertTrue(revoked.withPairingRevoked(mac.id).withProxyOnAfterPairing().userWantsProxyEnabled)
        assertTrue(on.withProxyOnAfterPairing().userWantsProxyEnabled)

        // The user's off stays, also with a revocation before or after it.
        val off = on.withProxyChoice(false)
        assertTrue(off.userExplicitlyDisabledProxy)
        assertFalse(off.withProxyOnAfterPairing().userWantsProxyEnabled)
        assertFalse(off.withPairingRevoked(mac.id).withProxyOnAfterPairing().userWantsProxyEnabled)
        assertFalse(revoked.withProxyChoice(false).withProxyOnAfterPairing().userWantsProxyEnabled)

        // Turning it on again ends that.
        val onAgain = off.withProxyChoice(true)
        assertFalse(onAgain.userExplicitlyDisabledProxy)
        assertTrue(onAgain.withPairingRevoked(mac.id).withProxyOnAfterPairing().userWantsProxyEnabled)
    }

    @Test
    fun syncMessageTellsWhetherTheProxyRuns() {
        fun state(wanted: Boolean, backend: ActivePrivilegeBackend, proxy: String?) = GatewayUiState().run {
            copy(
                userWantsProxyEnabled = wanted,
                privilegeStatus = privilegeStatus.copy(activeBackend = backend, currentGlobalHttpProxy = proxy),
            )
        }
        val direct = ActivePrivilegeBackend.DIRECT_WRITE_SECURE_SETTINGS
        val none = ActivePrivilegeBackend.NONE
        val mac = "192.168.1.10:7890"
        assertEquals(L10nKey.DEVICE_SYNC_PAIRED, state(true, direct, mac).syncMessageKey)
        assertEquals(L10nKey.DEVICE_SYNC_PROXY_OFF, state(false, direct, ":0").syncMessageKey)
        // The proxy of another app is not ours, and a failed write leaves ours off.
        assertEquals(L10nKey.DEVICE_SYNC_PROXY_OFF, state(false, none, mac).syncMessageKey)
        assertEquals(L10nKey.DEVICE_SYNC_PROXY_OFF, state(true, direct, ":0").syncMessageKey)
        assertEquals(L10nKey.DEVICE_SYNC_PROXY_NEEDS_PERMISSION, state(true, none, null).syncMessageKey)

        assertEquals("已同步，但代理未开启", L10n.tr(L10nKey.DEVICE_SYNC_PROXY_OFF, CompanionLocale.ZH))
        for (key in listOf(L10nKey.DEVICE_SYNC_PROXY_OFF, L10nKey.DEVICE_SYNC_PROXY_NEEDS_PERMISSION)) {
            assertEquals(6, CompanionLocale.entries.map { L10n.tr(key, it) }.toSet().size)
        }
    }

    private fun host(address: String, core: String?) = GatewayHostProfile(
        hostAddress = address,
        pairedIdentity = core?.let {
            PairedCompanionIdentity(
                clientId = "client-$address", coreInstanceIdHex = it, coreIdentityPubHex = "",
                registrationTier = 2, vaultPrivateKeyId = "key-$address",
            )
        },
    )

    /** Plays Core's side of the signed handshake for one pairing and checks every signature. */
    private class FakeCore(private val refusal: MockResponse? = null) : Dispatcher() {
        val clientKey = KirikaCrypto.generateP256KeyPair()
        private val coreKey = KirikaCrypto.generateP256KeyPair()
        private val ephemeral = KirikaCrypto.generateP256KeyPair()
        private val challengeId = KirikaCrypto.randomBytes(16)
        private val serverNonce = KirikaCrypto.randomBytes(32)
        private val sessionId = KirikaCrypto.randomBytes(32)
        private val sessionIdHex = KirikaCrypto.hexEncode(sessionId)
        private val expires = System.currentTimeMillis() / 1000L + 600L
        private var transcript = ByteArray(0)
        private var sessionKey = ByteArray(0)

        val identity = PairedCompanionIdentity(
            clientId = "old-client", coreInstanceIdHex = "11".repeat(16),
            coreIdentityPubHex = KirikaCrypto.hexEncode(coreKey.publicKeyX963_65),
            registrationTier = 2, vaultPrivateKeyId = "pair-priv-old-client",
        )
        val calls = mutableListOf<String>()
        var revokedClientId: String? = null

        suspend fun serve(block: suspend (origin: String, rpc: KirikaRpcClient) -> Unit) {
            val server = MockWebServer()
            server.dispatcher = this
            server.start()
            try {
                block(server.url("").toString().trimEnd('/'), KirikaRpcClient(clientFactory = { OkHttpClient() }))
            } finally {
                server.shutdown()
            }
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val method = request.path.orEmpty().removePrefix("/kirika.control.v1.AccessService/")
            calls.add(method)
            val raw = request.body.readByteArray()
            val body = Json.parseToJsonElement(raw.decodeToString()) as JsonObject
            fun text(name: String) = body.getValue(name).jsonPrimitive.content
            fun bytes(name: String) = checkNotNull(KirikaCrypto.base64Decode(text(name)))
            fun b64(data: ByteArray) = KirikaCrypto.base64Encode(data)

            return when (method) {
                "CreateAuthChallenge" -> {
                    transcript = KirikaCrypto.computeHandshakeTranscriptHash(
                        coreInstanceId16 = ByteArray(16) { 0x11 }, challengeId16 = challengeId,
                        serverNonce32 = serverNonce, clientNonce16 = bytes("clientNonce"),
                        serverEphemPub65 = ephemeral.publicKeyX963_65, clientEphemPub65 = bytes("clientEphemPub"),
                        clientId = text("clientId"), pairingGeneration = 1L,
                        registrationTier = 2, currentTlsTier = 1, effectiveTier = 1,
                    )
                    sessionKey = KirikaCrypto.deriveSessionHmacKey(
                        sharedSecret32 = KirikaCrypto.ecdhAgreeP256(ephemeral.privateKeyRaw32, bytes("clientEphemPub")),
                        serverNonce32 = serverNonce, clientNonce16 = bytes("clientNonce"),
                        transcriptHash32 = transcript, sessionId32 = sessionId,
                    )
                    ok(
                        """{"challengeId":"${b64(challengeId)}","serverNonce":"${b64(serverNonce)}",""" +
                            """"serverEphemPub":"${b64(ephemeral.publicKeyX963_65)}","effectiveTier":"1"}""",
                    )
                }
                "VerifyAuthChallenge" -> {
                    if (!KirikaCrypto.verifyP256Fixed64(clientKey.publicKeyX963_65, transcript, bytes("clientSig"))) {
                        return MockResponse().setResponseCode(401)
                    }
                    val proof = KirikaCrypto.signP256Fixed64(
                        coreKey.privateKeyRaw32,
                        KirikaCrypto.buildHandshakeS2CInput(transcript, sessionId, expires, effectiveTier = 1),
                    )
                    ok(
                        """{"sessionId":"${b64(sessionId)}","sessionIdHex":"$sessionIdHex",""" +
                            """"expiresUnixSecs":"$expires","serverSig":"${b64(proof)}"}""",
                    )
                }
                "RevokeClient" -> {
                    val auth = request.getHeader("Authorization").orEmpty()
                    fun field(name: String) = auth.substringAfter("$name=").substringBefore(',')
                    val expected = KirikaCrypto.formatAuthorizationHeader(
                        sessionHmacKey32 = sessionKey, sidHexLower = sessionIdHex, httpMethodUpper = "POST",
                        canonicalRoutedPath = request.path.orEmpty(), tsAsciiDecimal = field("ts"),
                        nonceHexLower = field("nonce"), rawBodyBytes = raw,
                    )
                    if (auth != expected) return MockResponse().setResponseCode(401)
                    refusal ?: ok("""{"pairingExisted":true}""").also { revokedClientId = text("clientId") }
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun ok(body: String) = MockResponse().setBody(body)
    }
}
