package network.shirabe.linker.core

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.shirabe.linker.net.KirikaRpcClient
import network.shirabe.linker.net.PairingPollStatus
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KirikaCryptoTest {

    @Test
    fun goldenVectorsMatchKirikaCoreAndIosCryptoKit() {
        val code16 = ByteArray(16) { 0x11 }
        val cid16 = ByteArray(16) { 0x22 }
        val wid16 = ByteArray(16) { 0x33 }
        val cand16 = ByteArray(16) { 0x44 }
        val fp32 = ByteArray(32) { 0x55 }
        val clientNonce32 = ByteArray(32) { 0x66 }
        val coreNonce32 = ByteArray(32) { 0x77 }
        val clientPub65 = ByteArray(65) { i -> if (i == 0) 0x04 else 0x88.toByte() }
        val corePub65 = ByteArray(65) { i -> if (i == 0) 0x04 else 0x99.toByte() }

        val manifest = KirikaCrypto.buildCanonicalManifest(listOf("pack.observer_basic"))
        assertEquals("packs=pack.observer_basic\nversion=1\n", manifest.toString(Charsets.UTF_8))
        val manifestHash = KirikaCrypto.sha256(manifest)

        val commit = KirikaCrypto.computeClientCommit(clientNonce32, clientPub65, manifestHash)
        assertEquals(
            "7edb9181986479fe230fa2c2a40e667dde4d85a608b358896bcc90780d4c76cc",
            KirikaCrypto.hexEncode(commit),
        )

        val c2s = KirikaCrypto.computeC2SCodeMac(
            pairingCode16 = code16,
            coreInstanceId16 = cid16,
            windowId16 = wid16,
            scope = KirikaPairingScope.REMOTE_T2,
            targetCertFp32 = fp32,
            clientCommit32 = commit,
        )
        assertEquals(
            "6a288ac6d0541950bfd37c3ee50cbb8ce1273627ee9ccdada4ab9e8ad79ad990",
            KirikaCrypto.hexEncode(c2s),
        )

        val s2c = KirikaCrypto.computeS2CCodeMac(
            pairingCode16 = code16,
            coreInstanceId16 = cid16,
            candidateId16 = cand16,
            scope = KirikaPairingScope.REMOTE_T2,
            targetCertFp32 = fp32,
            clientCommit32 = commit,
            coreNonce32 = coreNonce32,
            coreIdentityPub65 = corePub65,
        )
        assertEquals(
            "b4d827835c33d94e996b0c3637e8e0f4bd0213e4dc45f9f05fc768b6e67883ac",
            KirikaCrypto.hexEncode(s2c),
        )

        val sas = KirikaCrypto.computeSAS6Digit(
            coreInstanceId16 = cid16,
            candidateId16 = cand16,
            scope = KirikaPairingScope.REMOTE_T2,
            targetCertFp32 = fp32,
            coreIdentityPub65 = corePub65,
            clientNonce32 = clientNonce32,
            coreNonce32 = coreNonce32,
            clientPubkey65 = clientPub65,
            manifestHash32 = manifestHash,
        )
        assertEquals("207020", sas)

        val challengeId16 = ByteArray(16) { 0x12 }
        val clientNonce16 = ByteArray(16) { 0x34 }
        val transcriptHash = KirikaCrypto.computeHandshakeTranscriptHash(
            coreInstanceId16 = cid16,
            challengeId16 = challengeId16,
            serverNonce32 = coreNonce32,
            clientNonce16 = clientNonce16,
            serverEphemPub65 = corePub65,
            clientEphemPub65 = clientPub65,
            clientId = "cli_android_01",
            pairingGeneration = 1L,
            registrationTier = 2,
            currentTlsTier = 2,
            effectiveTier = 2,
        )
        assertEquals(
            "2911e45bbaf7e9143ef9c19f9f75cd8fb25dd363f9f86d86148197a71a0e13ab",
            KirikaCrypto.hexEncode(transcriptHash),
        )

        val sessionId32 = ByteArray(32) { 0xAB.toByte() }
        val sharedSecret32 = ByteArray(32) { 0xCD.toByte() }
        val sessionKey = KirikaCrypto.deriveSessionHmacKey(
            sharedSecret32 = sharedSecret32,
            serverNonce32 = coreNonce32,
            clientNonce16 = clientNonce16,
            transcriptHash32 = transcriptHash,
            sessionId32 = sessionId32,
        )
        assertEquals(
            "d4795eea78d70952523cba1e81e038711f2209a73ef0bcb6093eb4eb259b6b48",
            KirikaCrypto.hexEncode(sessionKey),
        )

        val sidHex = "a".repeat(64)
        val nonceHex = "b".repeat(32)
        val authHeader = KirikaCrypto.formatAuthorizationHeader(
            sessionHmacKey32 = ByteArray(32) { 0xAA.toByte() },
            sidHexLower = sidHex,
            httpMethodUpper = "POST",
            canonicalRoutedPath = "/kirika.control.v1.NetworkService/SelfRegisterCompanionDevice",
            tsAsciiDecimal = "1797600000",
            nonceHexLower = nonceHex,
            rawBodyBytes = "{}".toByteArray(Charsets.UTF_8),
        )
        assertEquals(
            "Kirika-HMAC-v1 sid=$sidHex, ts=1797600000, nonce=$nonceHex, mac=c6e63b7e96129295fb06fe5d6bfa52ad7b6dfa09553421018e199fea5b75f274",
            authHeader,
        )
    }

    @Test
    fun p256EcdsaSignVerifyAndDerP1363RoundTrip() {
        val kp = KirikaCrypto.generateP256KeyPair()
        assertEquals(32, kp.privateKeyRaw32.size)
        assertEquals(65, kp.publicKeyX963_65.size)
        assertEquals(0x04.toByte(), kp.publicKeyX963_65[0])

        val msg = "kirika-pair-pop-v1:test-message".toByteArray(Charsets.UTF_8)
        val sig64 = KirikaCrypto.signP256Fixed64(kp.privateKeyRaw32, msg)
        assertEquals(64, sig64.size)
        assertTrue(KirikaCrypto.verifyP256Fixed64(kp.publicKeyX963_65, msg, sig64))

        // Tampered message must fail
        val badMsg = msg.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        assertFalse(KirikaCrypto.verifyP256Fixed64(kp.publicKeyX963_65, badMsg, sig64))

        // Tampered signature must fail
        val badSig = sig64.copyOf().apply { this[63] = (this[63].toInt() xor 0x01).toByte() }
        assertFalse(KirikaCrypto.verifyP256Fixed64(kp.publicKeyX963_65, msg, badSig))

        // Edge-case DER <-> P1363 with leading zeros and high-bit set
        val synthetic64 = ByteArray(64).apply {
            this[0] = 0x00
            this[1] = 0x00
            this[2] = 0x7F
            this[31] = 0x01
            this[32] = 0x80.toByte()
            this[63] = 0xFF.toByte()
        }
        val der = KirikaCrypto.p1363ToDer(synthetic64)
        val roundTripped = KirikaCrypto.derToP1363(der)
        assertArrayEquals(synthetic64, roundTripped)
    }

    @Test
    fun p256EcdhSharedSecretIsSymmetric() {
        val alice = KirikaCrypto.generateP256KeyPair()
        val bob = KirikaCrypto.generateP256KeyPair()
        val secretA = KirikaCrypto.ecdhAgreeP256(alice.privateKeyRaw32, bob.publicKeyX963_65)
        val secretB = KirikaCrypto.ecdhAgreeP256(bob.privateKeyRaw32, alice.publicKeyX963_65)
        assertEquals(32, secretA.size)
        assertArrayEquals(secretA, secretB)
    }

    @Test
    fun pairingFragmentParserValidatesScopesAndRejectsMalformedInput() {
        val cid = "a".repeat(32)
        val wid = "b".repeat(32)
        val code = "A".repeat(22)
        val fpNonZero = "f".repeat(64)
        val fpZero = "0".repeat(64)

        val validT2 = ParsedKirikaPairingFragment.parse(
            "https://192.168.1.50:9443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fpNonZero",
        )
        assertEquals("https://192.168.1.50:9443", validT2.hostOrigin)
        assertEquals(KirikaPairingScope.REMOTE_T2, validT2.scope)
        assertEquals(16, validT2.pairingCode.size)

        // remote-t3 with all-zero fp is valid
        val validT3 = ParsedKirikaPairingFragment.parse(
            "http://192.168.1.50:9080/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t3&fp=$fpZero",
        )
        assertEquals(KirikaPairingScope.REMOTE_T3, validT3.scope)

        // remote-t3 with non-zero fp MUST be rejected
        var threw = false
        try {
            ParsedKirikaPairingFragment.parse(
                "http://192.168.1.50:9080/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t3&fp=$fpNonZero",
            )
        } catch (_: KirikaCryptoException.InvalidPairingFragment) {
            threw = true
        }
        assertTrue(threw)

        // Duplicate keys MUST be rejected
        var dupThrew = false
        try {
            ParsedKirikaPairingFragment.parse(
                "https://192.168.1.50:9443/pair#v=1&v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fpNonZero",
            )
        } catch (_: KirikaCryptoException.InvalidPairingFragment) {
            dupThrew = true
        }
        assertTrue(dupThrew)
    }

    @Test
    fun kirikaRpcClientEndToEndPairingHandshakeAndSelfRegister() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val coreIdentity = KirikaCrypto.generateP256KeyPair()
            val serverEphem = KirikaCrypto.generateP256KeyPair()
            val cidBytes = ByteArray(16) { 0x10 }
            val widBytes = ByteArray(16) { 0x20 }
            val candBytes = ByteArray(16) { 0x30 }
            val codeBytes = ByteArray(16) { 0x40 }
            val coreNonce = ByteArray(32) { 0x50 }
            val challengeId = ByteArray(16) { 0x60 }
            val serverNonce = ByteArray(32) { 0x70 }
            val sessionId = ByteArray(32) { 0x80.toByte() }
            val sessionIdHex = KirikaCrypto.hexEncode(sessionId)
            val fpZero = "0".repeat(64)
            val codeB64Url = KirikaCrypto.base64Encode(codeBytes)
                .replace('+', '-').replace('/', '_').trimEnd('=')

            val origin = server.url("").toString().trimEnd('/')
            val pairingUrl = "$origin/pair#v=1&cid=${KirikaCrypto.hexEncode(cidBytes)}" +
                "&wid=${KirikaCrypto.hexEncode(widBytes)}&code=$codeB64Url&scope=remote-t3&fp=$fpZero"
            val fragment = ParsedKirikaPairingFragment.parse(pairingUrl)
            val rpc = KirikaRpcClient(clientFactory = { OkHttpClient() })
            val json = Json { ignoreUnknownKeys = true }

            // Dynamic dispatcher verifying every client MAC / signature just like real Kirika Core!
            var capturedClientCommit: ByteArray? = null
            var capturedTranscriptHash: ByteArray? = null
            var capturedClientEphemPub: ByteArray? = null
            var capturedClientNonce16: ByteArray? = null
            var capturedClientPub: ByteArray? = null
            var derivedSessionKey: ByteArray? = null

            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    assertEquals("1", request.getHeader("Connect-Protocol-Version"))
                    val bodyStr = request.body.readUtf8()
                    val obj = json.parseToJsonElement(bodyStr).jsonObject
                    return when (request.path) {
                        "/kirika.control.v1.AccessService/SubmitPairingRequest" -> {
                            val commit = KirikaCrypto.base64Decode(obj["clientCommit"]!!.jsonPrimitive.content)!!
                            capturedClientCommit = commit
                            val s2c = KirikaCrypto.computeS2CCodeMac(
                                pairingCode16 = codeBytes,
                                coreInstanceId16 = cidBytes,
                                candidateId16 = candBytes,
                                scope = KirikaPairingScope.REMOTE_T3,
                                targetCertFp32 = ByteArray(32),
                                clientCommit32 = commit,
                                coreNonce32 = coreNonce,
                                coreIdentityPub65 = coreIdentity.publicKeyX963_65,
                            )
                            MockResponse().setBody(
                                """{"candidateId":"${KirikaCrypto.base64Encode(candBytes)}",""" +
                                    """"coreNonce":"${KirikaCrypto.base64Encode(coreNonce)}",""" +
                                    """"coreIdentityPub":"${KirikaCrypto.base64Encode(coreIdentity.publicKeyX963_65)}",""" +
                                    """"lockedRegistrationTier":"PLAIN_HTTP",""" +
                                    """"coreCodeMac":"${KirikaCrypto.base64Encode(s2c)}"}""",
                            )
                        }
                        "/kirika.control.v1.AccessService/ClaimPairingResult" -> {
                            if (obj.containsKey("reveal")) {
                                val rev = obj["reveal"]!!.jsonObject
                                val cNonce = KirikaCrypto.base64Decode(rev["clientNonce"]!!.jsonPrimitive.content)!!
                                val cPub = KirikaCrypto.base64Decode(rev["clientPubkey"]!!.jsonPrimitive.content)!!
                                val manifest = KirikaCrypto.base64Decode(rev["canonicalManifest"]!!.jsonPrimitive.content)!!
                                capturedClientPub = cPub
                                val sas = KirikaCrypto.computeSAS6Digit(
                                    coreInstanceId16 = cidBytes,
                                    candidateId16 = candBytes,
                                    scope = KirikaPairingScope.REMOTE_T3,
                                    targetCertFp32 = ByteArray(32),
                                    coreIdentityPub65 = coreIdentity.publicKeyX963_65,
                                    clientNonce32 = cNonce,
                                    coreNonce32 = coreNonce,
                                    clientPubkey65 = cPub,
                                    manifestHash32 = KirikaCrypto.sha256(manifest),
                                )
                                MockResponse().setBody("""{"pendingApproval":{"sas6digit":"$sas"}}""")
                            } else {
                                MockResponse().setBody("""{"approved":{"clientId":"cli_android_test","lockedRegistrationTier":"PLAIN_HTTP"}}""")
                            }
                        }
                        "/kirika.control.v1.AccessService/CreateAuthChallenge" -> {
                            capturedClientNonce16 = KirikaCrypto.base64Decode(obj["clientNonce"]!!.jsonPrimitive.content)!!
                            capturedClientEphemPub = KirikaCrypto.base64Decode(obj["clientEphemPub"]!!.jsonPrimitive.content)!!
                            MockResponse().setBody(
                                """{"challengeId":"${KirikaCrypto.base64Encode(challengeId)}",""" +
                                    """"serverNonce":"${KirikaCrypto.base64Encode(serverNonce)}",""" +
                                    """"serverEphemPub":"${KirikaCrypto.base64Encode(serverEphem.publicKeyX963_65)}",""" +
                                    """"effectiveTier":"PLAIN_HTTP","serverUnixSecs":"1797600000"}""",
                            )
                        }
                        "/kirika.control.v1.AccessService/VerifyAuthChallenge" -> {
                            val th = KirikaCrypto.computeHandshakeTranscriptHash(
                                coreInstanceId16 = cidBytes,
                                challengeId16 = challengeId,
                                serverNonce32 = serverNonce,
                                clientNonce16 = capturedClientNonce16!!,
                                serverEphemPub65 = serverEphem.publicKeyX963_65,
                                clientEphemPub65 = capturedClientEphemPub!!,
                                clientId = "cli_android_test",
                                pairingGeneration = 1L,
                                registrationTier = 1,
                                currentTlsTier = 1,
                                effectiveTier = 1,
                            )
                            capturedTranscriptHash = th
                            val cSig = KirikaCrypto.base64Decode(obj["clientSig"]!!.jsonPrimitive.content)!!
                            assertTrue(KirikaCrypto.verifyP256Fixed64(capturedClientPub!!, th, cSig))

                            val expires = 1797603600L
                            val s2cInput = KirikaCrypto.buildHandshakeS2CInput(th, sessionId, expires, 1)
                            val serverSig = KirikaCrypto.signP256Fixed64(coreIdentity.privateKeyRaw32, s2cInput)
                            val shared = KirikaCrypto.ecdhAgreeP256(serverEphem.privateKeyRaw32, capturedClientEphemPub!!)
                            derivedSessionKey = KirikaCrypto.deriveSessionHmacKey(
                                sharedSecret32 = shared,
                                serverNonce32 = serverNonce,
                                clientNonce16 = capturedClientNonce16!!,
                                transcriptHash32 = th,
                                sessionId32 = sessionId,
                            )
                            MockResponse().setBody(
                                """{"sessionId":"${KirikaCrypto.base64Encode(sessionId)}",""" +
                                    """"sessionIdHex":"$sessionIdHex",""" +
                                    """"expiresUnixSecs":"$expires",""" +
                                    """"effectiveTier":"PLAIN_HTTP",""" +
                                    """"serverSig":"${KirikaCrypto.base64Encode(serverSig)}"}""",
                            )
                        }
                        "/kirika.control.v1.NetworkService/SelfRegisterCompanionDevice" -> {
                            val auth = request.getHeader("Authorization").orEmpty()
                            assertTrue(auth.startsWith("Kirika-HMAC-v1 sid=$sessionIdHex, "))
                            assertEquals("LAN_DEVICE_KIND_ANDROID_PHONE", obj["deviceKind"]?.jsonPrimitive?.content)
                            assertEquals("Pixel 9 Pro", obj["modelIdentifier"]?.jsonPrimitive?.content)
                            assertEquals("Android", obj["osName"]?.jsonPrimitive?.content)
                            assertEquals("15", obj["osVersion"]?.jsonPrimitive?.content)
                            assertEquals("arm64-v8a", obj["cpuArch"]?.jsonPrimitive?.content)
                            assertEquals("Google Tensor G4", obj["chipName"]?.jsonPrimitive?.content)
                            MockResponse().setBody(
                                """{"deviceId":"companion:cli_android_test","observedPeerIp":"192.168.1.91",""" +
                                    """"observedPeerMac":"aa:bb:cc:dd:ee:ff","registeredInDevices":true,""" +
                                    """"managedInDhcp":true,"updatedUnixSecs":"1797600123",""" +
                                    """"eventsPath":"/api/v1/companion/events",""" +
                                    """"relayBootstrap":{"masqueAvailable":false,"httpProxyPort":7890}}""",
                            )
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            // 1. Begin pairing + verify SAS
            val pending = rpc.beginPairing(fragment, "Pixel Test")
            assertEquals(6, pending.sas6Digit.length)
            assertNotNull(capturedClientCommit)

            // 2. Poll approval
            val poll = rpc.pollPairingOnce(pending)
            assertTrue(poll is PairingPollStatus.Approved)
            val approved = poll as PairingPollStatus.Approved
            assertEquals("cli_android_test", approved.clientId)

            // 3. Handshake (RAM-only signed ECDH)
            val identity = PairedCompanionIdentity(
                clientId = approved.clientId,
                coreInstanceIdHex = fragment.coreInstanceIdHex,
                coreIdentityPubHex = KirikaCrypto.hexEncode(pending.coreIdentityPub),
                registrationTier = approved.lockedTier,
                pairingGeneration = 1L,
                vaultPrivateKeyId = "test-priv",
            )
            val session = rpc.performHandshake(origin, null, identity, pending.privateKeyRaw32)
            assertNotNull(capturedTranscriptHash)
            assertArrayEquals(derivedSessionKey, session.sessionHmacKey32)

            // 4. Signed SelfRegisterCompanionDevice RPC with rich hardware/OS/SoC metadata
            val regResp = rpc.selfRegisterCompanionDevice(
                hostOrigin = origin,
                pinnedFp = null,
                session = session,
                request = SelfRegisterCompanionDeviceRequestDto(
                    deviceName = "Google Pixel 9 Pro",
                    deviceModel = "Pixel 9 Pro",
                    osVersion = "15",
                    appVersion = "0.1.0",
                    currentSsid = "Home-5G",
                    reportedLanIpv4 = "192.168.1.91",
                    deviceKind = LAN_DEVICE_KIND_ANDROID_PHONE,
                    modelIdentifier = "Pixel 9 Pro",
                    osName = "Android",
                    cpuArch = "arm64-v8a",
                    chipName = "Google Tensor G4",
                ),
            )
            val snap = regResp.toSnapshot()
            assertEquals("companion:cli_android_test", snap.deviceId)
            assertEquals("192.168.1.91", snap.observedPeerIp)
            assertEquals("aa:bb:cc:dd:ee:ff", snap.observedPeerMac)
            assertTrue(snap.registeredInDevices)
            assertEquals(7890, regResp.relayBootstrap?.validHttpProxyPort)
            assertEquals("/api/v1/companion/events", regResp.effectiveEventsPath)
            assertEquals("/api/v1/companion/events", snap.effectiveEventsPath)
        } finally {
            server.shutdown()
        }
    }
}
