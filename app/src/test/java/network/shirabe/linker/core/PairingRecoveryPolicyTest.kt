package network.shirabe.linker.core

import kotlinx.coroutines.test.runTest
import network.shirabe.linker.net.ActiveKirikaSession
import network.shirabe.linker.net.CompanionSseStreamResult
import network.shirabe.linker.net.GatewayHealthProbeOutcome
import network.shirabe.linker.net.KirikaRpcClient
import network.shirabe.linker.net.KirikaRpcException
import network.shirabe.linker.net.PairingPollStatus
import network.shirabe.linker.net.PendingPairingSession
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class PairingRecoveryPolicyTest {

    @Test
    fun retryAfterParsingClampsTo1Through60DefaultsTo2AndEnforcesAuthAndBackgroundFloors() {
        // Default 2s when missing, blank, or unparseable
        assertEquals(2, CompanionRateLimitPolicy.parseRetryAfterSeconds(null))
        assertEquals(2, CompanionRateLimitPolicy.parseRetryAfterSeconds(""))
        assertEquals(2, CompanionRateLimitPolicy.parseRetryAfterSeconds("   "))
        assertEquals(2, CompanionRateLimitPolicy.parseRetryAfterSeconds("not-a-number"))
        assertNull(CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds(null))
        assertNull(CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds("   "))
        assertNull(CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds("invalid"))

        // Integer seconds clamped to 1..=60
        assertEquals(1, CompanionRateLimitPolicy.parseRetryAfterSeconds("0"))
        assertEquals(1, CompanionRateLimitPolicy.parseRetryAfterSeconds("-8"))
        assertEquals(1, CompanionRateLimitPolicy.parseRetryAfterSeconds("1"))
        assertEquals(7, CompanionRateLimitPolicy.parseRetryAfterSeconds(" 7 "))
        assertEquals(60, CompanionRateLimitPolicy.parseRetryAfterSeconds("60"))
        assertEquals(60, CompanionRateLimitPolicy.parseRetryAfterSeconds("180"))
        assertEquals(9, CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds("9"))

        // RFC 9110 HTTP-date Retry-After parsing + clamping
        val baseEpochMs = 1_797_700_000_000L
        val baseDateTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(baseEpochMs), ZoneOffset.UTC)
        val in15s = DateTimeFormatter.RFC_1123_DATE_TIME.format(baseDateTime.plusSeconds(15))
        val in300s = DateTimeFormatter.RFC_1123_DATE_TIME.format(baseDateTime.plusSeconds(300))
        val inPast = DateTimeFormatter.RFC_1123_DATE_TIME.format(baseDateTime.minusSeconds(10))
        assertEquals(15, CompanionRateLimitPolicy.parseRetryAfterSeconds(in15s, nowEpochMs = baseEpochMs))
        assertEquals(60, CompanionRateLimitPolicy.parseRetryAfterSeconds(in300s, nowEpochMs = baseEpochMs))
        assertEquals(1, CompanionRateLimitPolicy.parseRetryAfterSeconds(inPast, nowEpochMs = baseEpochMs))

        // 401 re-handshake delay >= 1,200ms (clears Kirika Gateway's 1,000ms backoff_base_ms)
        assertEquals(1_200L, CompanionRateLimitPolicy.authRetryDelayMs(null))
        assertEquals(1_200L, CompanionRateLimitPolicy.authRetryDelayMs(1))
        assertEquals(4_000L, CompanionRateLimitPolicy.authRetryDelayMs(4))
        assertEquals(60_000L, CompanionRateLimitPolicy.authRetryDelayMs(999))

        // Background SSE / standby /health backoff on 429 >= max(retryAfter, 5s)
        assertEquals(5_000L, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(1))
        assertEquals(5_000L, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(2))
        assertEquals(5_000L, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(5))
        assertEquals(12_000L, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(12))
        assertEquals(60_000L, CompanionRateLimitPolicy.backgroundRateLimitBackoffMs(120))
    }

    @Test
    fun pairingErrorClassifierDetectsWindowClosedAndRateLimitWithoutFalsePositives() {
        val closedRaw =
            """Gateway RPC HTTP 400: {"code":"failed_precondition","message":"error.pairing_window_closed"}"""
        val closedKind = PairingErrorClassifier.classify(rawMessage = closedRaw, httpStatusCode = 400)
        assertEquals(PairingErrorKind.PairingWindowClosed, closedKind)
        assertTrue(closedKind.requiresNewQrScan)
        assertFalse(closedKind.canRetrySameLink)
        assertEquals(L10nKey.PAIR_WINDOW_CLOSED_ERROR, closedKind.localizedExplanationKey)

        assertEquals(
            PairingErrorKind.PairingWindowClosed,
            PairingErrorClassifier.classify("pairing_window_closed"),
        )
        assertEquals(
            PairingErrorKind.PairingWindowClosed,
            PairingErrorClassifier.classify("Pairing window has closed on Mac"),
        )

        // HTTP 429 & rate-limited text
        val rlFormatted = PairingErrorClassifier.classify(
            """Gateway RPC HTTP 429 (Retry-After: 7s): {"code":"resource_exhausted"}""",
        )
        assertEquals(PairingErrorKind.RateLimited(retryAfterSeconds = 7), rlFormatted)
        assertFalse(rlFormatted.requiresNewQrScan)
        assertTrue(rlFormatted.canRetrySameLink)
        assertEquals(L10nKey.PAIR_RATE_LIMITED_ERROR, rlFormatted.localizedExplanationKey)

        val rlStatus = PairingErrorClassifier.classify(
            rawMessage = "Try again later",
            httpStatusCode = 429,
            retryAfterSeconds = 90,
        )
        assertEquals(PairingErrorKind.RateLimited(retryAfterSeconds = 60), rlStatus)

        assertEquals(
            PairingErrorKind.RateLimited(retryAfterSeconds = null),
            PairingErrorClassifier.classify("""{"code":"resource_exhausted","message":"RateLimited"}"""),
        )

        // Must NOT false-positive on generic transport errors or digits like "4290"
        val genericPort = PairingErrorClassifier.classify(
            "Could not connect to https://192.168.1.42:4290/pair: timed out",
        )
        assertEquals(PairingErrorKind.Generic, genericPort)
        assertFalse(genericPort.requiresNewQrScan)
        assertTrue(genericPort.canRetrySameLink)
        assertNull(genericPort.localizedExplanationKey)
    }

    @Test
    fun kirikaRpcClientRetries429WithRetryAfterInPairingPollAndSurfaces429OnHealthAndSse() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val recordedDelays = mutableListOf<Long>()
            val origin = server.url("").toString().trimEnd('/')
            val rpc = KirikaRpcClient(
                clientFactory = { OkHttpClient() },
                sseReadTimeoutSeconds = 5L,
                delayFn = { ms -> recordedDelays.add(ms) },
            )

            val keyPair = KirikaCrypto.generateP256KeyPair()
            val fragment = ParsedKirikaPairingFragment(
                hostOrigin = origin,
                coreInstanceId = ByteArray(16) { 0x11 },
                coreInstanceIdHex = "11".repeat(16),
                windowId = ByteArray(16) { 0x22 },
                windowIdHex = "22".repeat(16),
                pairingCode = ByteArray(16) { 0x33 },
                scope = KirikaPairingScope.REMOTE_T2,
                targetCertFp = ByteArray(32) { 0x44 },
                targetCertFpHex = "44".repeat(32),
                suggestedSsid = null,
            )
            val pending = PendingPairingSession(
                parsed = fragment,
                candidateId = ByteArray(16) { 0x55 },
                coreIdentityPub = keyPair.publicKeyX963_65,
                privateKeyRaw32 = keyPair.privateKeyRaw32,
                lockedTier = 2,
                sas6Digit = "123456",
            )

            // 1. pollPairingOnce: 429 (Retry-After: 3) -> 429 (no header, default 2s) -> 200 Approved
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "3").setBody("slow down"))
            server.enqueue(MockResponse().setResponseCode(429).setBody("still busy"))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"approved":{"clientId":"cli_ok","lockedRegistrationTier":"LAN_HTTPS"}}"""),
            )

            val pollResult = rpc.pollPairingOnce(pending)
            assertEquals(PairingPollStatus.Approved(clientId = "cli_ok", lockedTier = 2), pollResult)
            assertEquals(listOf(3_000L, 2_000L), recordedDelays)

            // 2. pollPairingOnce exhausting bounded retries throws typed RateLimited
            recordedDelays.clear()
            repeat(CompanionRateLimitPolicy.MAX_PAIRING_RATE_LIMIT_RETRIES + 1) {
                server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "4").setBody("rate_limited"))
            }
            try {
                rpc.pollPairingOnce(pending)
                fail("Expected KirikaRpcException.RateLimited")
            } catch (rl: KirikaRpcException.RateLimited) {
                assertEquals(4, rl.retryAfterSeconds)
                assertEquals(
                    List(CompanionRateLimitPolicy.MAX_PAIRING_RATE_LIMIT_RETRIES) { 4_000L },
                    recordedDelays,
                )
            }

            // 3. Health probe & SSE surface typed 429 (clamped Retry-After) and 401 (optional Retry-After)
            val session = ActiveKirikaSession(
                sessionIdHex = "a".repeat(64),
                sessionHmacKey32 = ByteArray(32) { 0x77 },
                expiresUnixSecs = 1_900_000_000L,
                clockOffsetSecs = 0L,
            )

            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "95").setBody("limit"))
            val health429 = rpc.probeGatewayHealth(origin, null, session)
            assertEquals(GatewayHealthProbeOutcome.RateLimited(retryAfterSeconds = 60, detail = "limit"), health429)

            server.enqueue(MockResponse().setResponseCode(401).addHeader("Retry-After", "3").setBody("expired"))
            val health401 = rpc.probeGatewayHealth(origin, null, session)
            assertEquals(GatewayHealthProbeOutcome.Unauthorized(retryAfterSeconds = 3), health401)

            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "11").setBody("sse limit"))
            val sse429 = rpc.streamCompanionEvents(origin, null, session, onEvent = {})
            assertEquals(CompanionSseStreamResult.RateLimited(retryAfterSeconds = 11, detail = "sse limit"), sse429)

            server.enqueue(MockResponse().setResponseCode(401).addHeader("Retry-After", "2"))
            val sse401 = rpc.streamCompanionEvents(origin, null, session, onEvent = {})
            assertEquals(CompanionSseStreamResult.Unauthorized(retryAfterSeconds = 2), sse401)
        } finally {
            server.shutdown()
        }
    }
}
