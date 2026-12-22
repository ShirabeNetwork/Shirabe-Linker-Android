package network.shirabe.linker.core

import kotlinx.coroutines.test.runTest
import network.shirabe.linker.net.ActiveKirikaSession
import network.shirabe.linker.net.CompanionSseStreamResult
import network.shirabe.linker.net.GatewayHealthProbeOutcome
import network.shirabe.linker.net.KirikaRpcClient
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayLifecycleSseTest {

    @Test
    fun kirikaReqV1GetSigningUsesEmptyQueryContentTypeTimeoutAndBody() {
        val key = ByteArray(32) { 0x5A }
        val sid = "c".repeat(64)
        val nonce = "d".repeat(32)
        val ts = "1797600500"
        val emptySha256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

        for (path in listOf(DEFAULT_COMPANION_EVENTS_PATH, DEFAULT_GATEWAY_HEALTH_PATH)) {
            val expectedCanonical = listOf(
                "kirika-req-v1",
                sid,
                "GET",
                path,
                emptySha256,
                "",
                "1",
                "",
                ts,
                nonce,
                emptySha256,
            ).joinToString("\n").toByteArray(Charsets.UTF_8)

            val builtCanonical = KirikaCrypto.buildCanonicalRequest(
                sidHexLower = sid,
                httpMethodUpper = "GET",
                canonicalRoutedPath = path,
                rawQueryBytes = ByteArray(0),
                canonicalContentType = "",
                connectProtocolVersion = "1",
                effectiveTimeoutHeader = "",
                tsAsciiDecimal = ts,
                nonceHexLower = nonce,
                rawBodyBytes = ByteArray(0),
            )
            assertEquals(
                expectedCanonical.toString(Charsets.UTF_8),
                builtCanonical.toString(Charsets.UTF_8),
            )

            val expectedMac = KirikaCrypto.hexEncode(KirikaCrypto.hmacSha256(key, expectedCanonical))
            val actualHeader = KirikaCrypto.formatSignedGetAuthorizationHeader(
                sessionHmacKey32 = key,
                sidHexLower = sid,
                canonicalRoutedPath = path,
                tsAsciiDecimal = ts,
                nonceHexLower = nonce,
            )
            assertEquals(
                "Kirika-HMAC-v1 sid=$sid, ts=$ts, nonce=$nonce, mac=$expectedMac",
                actualHeader,
            )
        }
    }

    @Test
    fun sseParserIgnoresKeepaliveAndDecodesStatusAndAllFiveOfflineReasons() {
        val stream = buildString {
            append(": keepalive\n")
            append("\n")
            append("event: status\n")
            append("data: {\"online\":true,\"relay_available\":true,\"generation\":7}\n")
            append("\n")
            append(": keepalive\r\n")
            append("event: gateway_going_offline\r\n")
            append("data: {\"reason\":\"restarting\",\"expect_return\":true,\"grace_ms\":250}\r\n")
            append("\r\n")
            append("event: gateway_going_offline\n")
            append("data: {\"reason\":\"gateway_disabled\",\"expect_return\":false,\"grace_ms\":150}\n")
            append("\n")
            append("event: gateway_going_offline\n")
            append("data: {\"reason\":\"enhanced_mode_disabled\",\"expect_return\":false,\"grace_ms\":200}\n")
            append("\n")
            append("event: gateway_going_offline\n")
            append("data: {\"reason\":\"shutting_down\",\"expect_return\":false,\"grace_ms\":300}\n")
            append("\n")
            append("event: gateway_going_offline\n")
            append("data: {\"reason\":\"revoked\",\"expect_return\":false,\"grace_ms\":0}\n")
            append("\n")
            append("event: future_notice\n")
            append("data: {\"hello\":\"world\"}\n")
            append("\n")
        }

        val parser = CompanionSseParser()
        val events = parser.parseAll(stream)
        assertEquals(7, events.size)

        assertEquals(
            CompanionGatewaySseEvent.Status(online = true, relayAvailable = true, generation = 7L),
            events[0],
        )
        assertEquals(
            CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.RESTARTING,
                expectReturn = true,
                graceMs = 250L,
            ),
            events[1],
        )
        assertEquals(
            CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.GATEWAY_DISABLED,
                expectReturn = false,
                graceMs = 150L,
            ),
            events[2],
        )
        assertEquals(
            CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.ENHANCED_MODE_DISABLED,
                expectReturn = false,
                graceMs = 200L,
            ),
            events[3],
        )
        assertEquals(
            CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.SHUTTING_DOWN,
                expectReturn = false,
                graceMs = 300L,
            ),
            events[4],
        )
        assertEquals(
            CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.REVOKED,
                expectReturn = false,
                graceMs = 0L,
            ),
            events[5],
        )
        assertEquals(
            CompanionGatewaySseEvent.Unknown(eventType = "future_notice", rawData = """{"hello":"world"}"""),
            events[6],
        )
    }

    @Test
    fun lifecycleStateMachineWipesPairingOnlyOnRevoked() {
        val sm = GatewayLifecycleStateMachine()
        sm.onSseConnected()
        assertEquals(GatewayLifecycleState.CONNECTED, sm.state)

        val actions = sm.onSseEvent(
            event = CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.REVOKED,
                expectReturn = false,
                graceMs = 0L,
            ),
            userWantsProxyEnabled = true,
            isOnHomeWifi = true,
        )
        assertEquals(GatewayLifecycleState.REVOKED, sm.state)
        assertEquals(GatewayOfflineReason.REVOKED, sm.lastOfflineReason)
        assertEquals(
            listOf(
                GatewayLifecycleAction.ClearSystemProxy,
                GatewayLifecycleAction.ClearCachedRelayState,
                GatewayLifecycleAction.DeletePairingCredentials,
                GatewayLifecycleAction.ShowRevokedNotice,
            ),
            actions,
        )

        // Revoked device must NEVER auto-resume on subsequent /health probes.
        val healthAfterRevoke = sm.onHealthProbeResult(
            health = GatewayHealthStatus(online = true, relayAvailable = true, generation = 9L),
            userWantsProxyEnabled = true,
            isOnHomeWifi = true,
        )
        assertTrue(healthAfterRevoke.isEmpty())
        assertEquals(GatewayLifecycleState.REVOKED, sm.state)
    }

    @Test
    fun lifecycleStateMachinePausesRetainsPairingAndAutoResumesForAllFourNonRevokedReasons() {
        val nonRevokedReasons = listOf(
            GatewayOfflineReason.RESTARTING to true,
            GatewayOfflineReason.GATEWAY_DISABLED to false,
            GatewayOfflineReason.ENHANCED_MODE_DISABLED to false,
            GatewayOfflineReason.SHUTTING_DOWN to false,
        )

        for ((reason, expectReturn) in nonRevokedReasons) {
            val sm = GatewayLifecycleStateMachine()
            sm.onSseConnected()

            val pauseActions = sm.onSseEvent(
                event = CompanionGatewaySseEvent.GatewayGoingOffline(
                    reason = reason,
                    expectReturn = expectReturn,
                    graceMs = 250L,
                ),
                userWantsProxyEnabled = true,
                isOnHomeWifi = true,
            )
            assertEquals("Expected STANDBY_PAUSED for $reason", GatewayLifecycleState.STANDBY_PAUSED, sm.state)
            assertEquals(reason, sm.lastOfflineReason)
            assertFalse("Pairing must NOT be wiped for $reason", pauseActions.contains(GatewayLifecycleAction.DeletePairingCredentials))
            assertEquals(
                listOf(
                    GatewayLifecycleAction.ClearSystemProxy,
                    GatewayLifecycleAction.ClearCachedRelayState,
                    GatewayLifecycleAction.EnterStandbyAndProbeHealth(
                        reason = reason,
                        expectReturn = expectReturn,
                        graceMs = 250L,
                    ),
                ),
                pauseActions,
            )

            // Offline /health keeps standby state with zero actions.
            val stillOffline = sm.onHealthProbeResult(
                health = GatewayHealthStatus(online = false, relayAvailable = false),
                userWantsProxyEnabled = true,
                isOnHomeWifi = true,
            )
            assertTrue(stillOffline.isEmpty())
            assertEquals(GatewayLifecycleState.STANDBY_PAUSED, sm.state)

            // Online /health while on Home Wi-Fi triggers refresh + proxy re-apply + SSE re-subscribe.
            val resumeActions = sm.onHealthProbeResult(
                health = GatewayHealthStatus(online = true, relayAvailable = true, generation = 2L),
                userWantsProxyEnabled = true,
                isOnHomeWifi = true,
            )
            assertEquals(GatewayLifecycleState.CONNECTED, sm.state)
            assertNull(sm.lastOfflineReason)
            assertEquals(
                listOf(GatewayLifecycleAction.RefreshRegistrationAndResume(shouldReapplyProxy = true)),
                resumeActions,
            )
        }
    }

    @Test
    fun lifecycleStateMachineSkipsProxyReapplyOffHomeWifiAndClearsStaleRelayOnFalseOrFailure() {
        val sm = GatewayLifecycleStateMachine()
        sm.onSseConnected()

        // relay_available == false while online stops the relay. Core has not withdrawn the token.
        val relayOffActions = sm.onSseEvent(
            event = CompanionGatewaySseEvent.Status(online = true, relayAvailable = false, generation = 3L),
            userWantsProxyEnabled = true,
            isOnHomeWifi = true,
        )
        assertEquals(GatewayLifecycleState.CONNECTED, sm.state)
        assertEquals(listOf(GatewayLifecycleAction.SuspendCachedRelayState), relayOffActions)

        // Pause -> recover while NOT on Home Wi-Fi -> must NOT re-apply proxy.
        sm.onSseEvent(
            event = CompanionGatewaySseEvent.GatewayGoingOffline(
                reason = GatewayOfflineReason.RESTARTING,
                expectReturn = true,
                graceMs = 250L,
            ),
            userWantsProxyEnabled = true,
            isOnHomeWifi = false,
        )
        val resumeAway = sm.onHealthProbeResult(
            health = GatewayHealthStatus(online = true, relayAvailable = false),
            userWantsProxyEnabled = true,
            isOnHomeWifi = false,
        )
        assertEquals(
            listOf(
                GatewayLifecycleAction.SuspendCachedRelayState,
                GatewayLifecycleAction.RefreshRegistrationAndResume(shouldReapplyProxy = false),
            ),
            resumeAway,
        )

        // Refresh failure during resume returns cleanly to STANDBY_PAUSED without applying stale creds.
        val failedRefreshActions = sm.onResumeRefreshFailed()
        assertEquals(GatewayLifecycleState.STANDBY_PAUSED, sm.state)
        assertTrue(failedRefreshActions.contains(GatewayLifecycleAction.ClearSystemProxy))
        assertTrue(failedRefreshActions.contains(GatewayLifecycleAction.SuspendCachedRelayState))
        assertFalse(failedRefreshActions.contains(GatewayLifecycleAction.ClearCachedRelayState))
        assertTrue(failedRefreshActions.any { it is GatewayLifecycleAction.EnterStandbyAndProbeHealth })
    }

    @Test
    fun kirikaRpcClientSignsGetEventsAndHealthWithoutBearerTokenAndHandles401Rehandshake() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val sessionKey = ByteArray(32) { 0x3C }
            val sessionIdHex = "f".repeat(64)
            val session = ActiveKirikaSession(
                sessionIdHex = sessionIdHex,
                sessionHmacKey32 = sessionKey,
                expiresUnixSecs = 1_900_000_000L,
                clockOffsetSecs = 0L,
            )

            val seenNonces = LinkedHashSet<String>()
            var healthCallCount = 0

            fun verifySignedGet(request: RecordedRequest, expectedPath: String) {
                assertEquals("GET", request.method)
                assertEquals(expectedPath, request.path)
                assertEquals("1", request.getHeader("Connect-Protocol-Version"))
                // NO Content-Type and NO MASQUE Bearer token on signed GET endpoints.
                assertNull(request.getHeader("Content-Type"))
                val auth = request.getHeader("Authorization").orEmpty()
                assertTrue("Expected Kirika-HMAC-v1 header, got: $auth", auth.startsWith("Kirika-HMAC-v1 "))
                assertFalse(auth.contains("Bearer", ignoreCase = true))

                val parts = auth.removePrefix("Kirika-HMAC-v1 ")
                    .split(',')
                    .associate { kv ->
                        val eq = kv.indexOf('=')
                        kv.substring(0, eq).trim() to kv.substring(eq + 1).trim()
                    }
                val sid = parts["sid"]!!
                val ts = parts["ts"]!!
                val nonce = parts["nonce"]!!
                val mac = parts["mac"]!!
                assertEquals(sessionIdHex, sid)
                assertEquals(32, nonce.length)
                assertTrue("Nonce must be fresh per request", seenNonces.add(nonce))

                val expectedHeader = KirikaCrypto.formatSignedGetAuthorizationHeader(
                    sessionHmacKey32 = sessionKey,
                    sidHexLower = sid,
                    canonicalRoutedPath = expectedPath,
                    tsAsciiDecimal = ts,
                    nonceHexLower = nonce,
                )
                assertEquals(expectedHeader, auth)
                assertEquals(64, mac.length)
            }

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.path) {
                        DEFAULT_COMPANION_EVENTS_PATH -> {
                            verifySignedGet(request, DEFAULT_COMPANION_EVENTS_PATH)
                            val sseBody = buildString {
                                append(": keepalive\n\n")
                                append("event: status\n")
                                append("data: {\"online\":true,\"relay_available\":true,\"generation\":1}\n\n")
                                append("event: gateway_going_offline\n")
                                append("data: {\"reason\":\"restarting\",\"expect_return\":true,\"grace_ms\":250}\n\n")
                            }
                            MockResponse()
                                .setResponseCode(200)
                                .addHeader("Content-Type", "text/event-stream")
                                .setBody(sseBody)
                        }
                        DEFAULT_GATEWAY_HEALTH_PATH -> {
                            verifySignedGet(request, DEFAULT_GATEWAY_HEALTH_PATH)
                            healthCallCount += 1
                            when (healthCallCount) {
                                1 -> MockResponse().setResponseCode(401).setBody("""{"error":"session_expired"}""")
                                2 -> MockResponse().setResponseCode(200).setBody("""{"online":false,"relay_available":false}""")
                                else -> MockResponse().setResponseCode(200).setBody("""{"online":true,"relay_available":true,"generation":2}""")
                            }
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val origin = server.url("").toString().trimEnd('/')
            val rpc = KirikaRpcClient(
                clientFactory = { OkHttpClient() },
                sseReadTimeoutSeconds = 5L,
            )

            // 1. Stream SSE events
            val received = mutableListOf<CompanionGatewaySseEvent>()
            var connectedCalled = false
            val sseResult = rpc.streamCompanionEvents(
                hostOrigin = origin,
                pinnedFp = null,
                session = session,
                onConnected = { connectedCalled = true },
                onEvent = { received.add(it) },
            )
            assertTrue(connectedCalled)
            assertEquals(CompanionSseStreamResult.Ended, sseResult)
            assertEquals(2, received.size)
            assertEquals(
                CompanionGatewaySseEvent.Status(online = true, relayAvailable = true, generation = 1L),
                received[0],
            )
            assertEquals(
                CompanionGatewaySseEvent.GatewayGoingOffline(
                    reason = GatewayOfflineReason.RESTARTING,
                    expectReturn = true,
                    graceMs = 250L,
                ),
                received[1],
            )

            // 2. Signed GET /health: 401 -> Unauthorized (triggers P-256 re-handshake), online:false -> Offline, online:true -> Online
            assertEquals(
                GatewayHealthProbeOutcome.Unauthorized(),
                rpc.probeGatewayHealth(origin, null, session),
            )
            assertTrue(
                rpc.probeGatewayHealth(origin, null, session) is GatewayHealthProbeOutcome.Offline,
            )
            val onlineOutcome = rpc.probeGatewayHealth(origin, null, session)
            assertEquals(
                GatewayHealthProbeOutcome.Online(
                    GatewayHealthStatus(online = true, relayAvailable = true, generation = 2L),
                ),
                onlineOutcome,
            )

            // All 4 signed GET requests used distinct 32-hex nonces.
            assertEquals(4, seenNonces.size)
            val nonceList = seenNonces.toList()
            assertNotEquals(nonceList[0], nonceList[1])
        } finally {
            server.shutdown()
        }
    }
}
