package network.shirabe.linker.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import network.shirabe.linker.net.ActiveKirikaSession
import network.shirabe.linker.net.KirikaRpcClient
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewaySoftStandbyTest {
    private val session = ActiveKirikaSession("c".repeat(64), ByteArray(32), 1_900_000_000L, 0)
    private val rpc = KirikaRpcClient(clientFactory = { OkHttpClient() })
    private val disabled = CompanionGatewaySseEvent.GatewayGoingOffline(
        GatewayOfflineReason.ENHANCED_MODE_DISABLED, false, 250, keepStream = true,
    )
    private val online = CompanionGatewaySseEvent.Status(true, true, 42)
    private val pause = "event: gateway_going_offline\ndata: " +
        """{"reason":"enhanced_mode_disabled","expect_return":false,"grace_ms":250,"keep_stream":true}""" + "\n\n"
    private val offlineStatus = "event: status\ndata: " +
        """{"online":false,"relay_available":false,"generation":42}""" + "\n\n"
    private val resume = "event: status\ndata: " +
        """{"online":true,"relay_available":true,"generation":42}""" + "\n\n"

    @Test
    fun softPauseAndResumeUseOneSignedStreamWithNoHealthProbe() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(pause + offlineStatus + ": keepalive\n\n" + resume + resume))
            val sm = GatewayLifecycleStateMachine()
            val actions = mutableListOf<GatewayLifecycleAction>()
            val states = mutableListOf<GatewayLifecycleState>()
            rpc.streamCompanionEvents(server.url("/").toString(), null, session, onConnected = sm::onSseConnected) {
                actions += sm.onSseEvent(it, true, true)
                states += sm.state
            }
            assertEquals(1, server.requestCount)
            assertEquals(listOf(GatewayLifecycleState.SOFT_STANDBY, GatewayLifecycleState.SOFT_STANDBY,
                GatewayLifecycleState.CONNECTED, GatewayLifecycleState.CONNECTED), states)
            assertEquals(listOf(
                GatewayLifecycleAction.ClearSystemProxy,
                GatewayLifecycleAction.ClearCachedRelayState,
                GatewayLifecycleAction.RefreshRegistrationAndResume(true),
            ), actions)
        }
    }

    @Test
    fun softStandbyIgnoresHealthFalseReadinessStaleEventsAndUserOptOut() {
        for (reason in listOf(GatewayOfflineReason.GATEWAY_DISABLED, GatewayOfflineReason.ENHANCED_MODE_DISABLED)) {
            val sm = GatewayLifecycleStateMachine()
            sm.onSseEvent(disabled.copy(reason = reason), true, true)
            assertTrue(sm.onHealthProbeResult(GatewayHealthStatus(true, true), true, true).isEmpty())
            assertTrue(sm.onSseEvent(online.copy(relayAvailable = false), true, true).isEmpty())
            assertTrue(sm.onSseEvent(online, true, false).isEmpty())
            assertEquals(GatewayLifecycleState.SOFT_STANDBY, sm.state)
            assertEquals(reason, sm.lastOfflineReason)
            assertTrue(sm.onSseEvent(online, false, true).isEmpty())
            sm.onLanDeparture()
            assertTrue(sm.onSseEvent(online, true, true).isEmpty())
            assertTrue(sm.onHealthProbeResult(GatewayHealthStatus(true), true, true).isEmpty())
            assertEquals(GatewayLifecycleState.LEFT_REGISTERED_LAN, sm.state)
        }
    }

    @Test
    fun missingOrNonBooleanFlagClosesBeforeStaleStatusAndRevocationAlwaysWins() = runBlocking {
        for (flag in listOf("", ""","keep_stream":false""", ""","keep_stream":"true"""", ""","keep_stream":{}""")) {
            val frame = """{"reason":"gateway_disabled"$flag}"""
            val event = CompanionSseParser.parseTypedEvent("gateway_going_offline", frame)
                as CompanionGatewaySseEvent.GatewayGoingOffline
            assertFalse(event.keepStream)
        }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(pause.replace("true", "false") + resume))
            val events = mutableListOf<CompanionGatewaySseEvent>()
            rpc.streamCompanionEvents(server.url("/").toString(), null, session) { events.add(it) }
            assertEquals(listOf(disabled.copy(keepStream = false)), events)
        }
        val sm = GatewayLifecycleStateMachine()
        sm.onSseEvent(disabled, true, true)
        val revoked = sm.onSseEvent(disabled.copy(reason = GatewayOfflineReason.REVOKED), true, true)
        assertTrue(GatewayLifecycleAction.DeletePairingCredentials in revoked)
        assertTrue(sm.onSseEvent(disabled, true, true).isEmpty())
        assertEquals(GatewayLifecycleState.REVOKED, sm.state)
    }

    @Test
    fun onlyHardStandbyHasSlowHealthFallbackEvenAfterStreamLoss() {
        for (state in GatewayLifecycleState.entries) {
            if (state != GatewayLifecycleState.STANDBY_PAUSED) assertEquals(null, state.fallbackDelayMs())
        }
        val sm = GatewayLifecycleStateMachine()
        sm.onSseEvent(disabled, true, true)
        assertEquals(null, sm.state.fallbackDelayMs())
        sm.onResumeRefreshFailed()
        assertEquals(60_000L, sm.state.fallbackDelayMs(250))
        assertEquals(90_000L, sm.state.fallbackDelayMs(90_000))
        sm.onLanDeparture()
        assertTrue(sm.onResumeRefreshFailed().isEmpty())
        assertEquals(null, sm.state.fallbackDelayMs())
    }

    @Test
    fun cancellingAnIdleStreamClosesReadWithoutWaitingForServerTimeout() = runBlocking {
        MockWebServer().use { server ->
            // Leave the final byte pending. The server waits for the client to close the socket.
            server.enqueue(MockResponse().setBody(pause).setHeader("Content-Length", pause.length + 1))
            val first = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                rpc.streamCompanionEvents(server.url("/").toString(), null, session) { first.complete(Unit) }
            }
            withTimeout(3_000) {
                first.await()
                job.cancelAndJoin()
            }
        }
    }
}
