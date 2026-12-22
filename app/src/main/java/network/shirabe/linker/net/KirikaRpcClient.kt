package network.shirabe.linker.net

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import network.shirabe.linker.core.CompanionGatewaySseEvent
import network.shirabe.linker.core.CompanionRateLimitPolicy
import network.shirabe.linker.core.CompanionSseParser
import network.shirabe.linker.core.DEFAULT_COMPANION_EVENTS_PATH
import network.shirabe.linker.core.DEFAULT_GATEWAY_HEALTH_PATH
import network.shirabe.linker.core.GatewayHealthParser
import network.shirabe.linker.core.GatewayHealthStatus
import network.shirabe.linker.core.KirikaCrypto
import network.shirabe.linker.core.PairedCompanionIdentity
import network.shirabe.linker.core.ParsedKirikaPairingFragment
import network.shirabe.linker.core.SelfRegisterCompanionDeviceRequestDto
import network.shirabe.linker.core.SelfRegisterCompanionDeviceResponseDto
import network.shirabe.linker.core.sanitizeCompanionEventsPath
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

sealed class KirikaRpcException(message: String) : Exception(message) {
    class InvalidEndpoint : KirikaRpcException("Invalid Mac Gateway URL.")
    class Unauthorized(val body: String, val retryAfterSeconds: Int? = null) :
        KirikaRpcException("Gateway session expired or unauthorized: $body")

    class RateLimited(val retryAfterSeconds: Int, val body: String = "") :
        KirikaRpcException(
            buildString {
                append("Gateway RPC HTTP 429 (Retry-After: ${retryAfterSeconds}s)")
                if (body.isNotEmpty()) {
                    append(": ")
                    append(body)
                }
            },
        )

    class HttpStatus(val code: Int, val body: String) :
        KirikaRpcException("Gateway RPC HTTP $code: $body")

    class Unimplemented :
        KirikaRpcException("Mac Kirika Core does not expose SelfRegisterCompanionDevice yet.")

    class MalformedResponse(detail: String) :
        KirikaRpcException("Malformed Core response: $detail")

    class CryptoMismatch(detail: String) :
        KirikaRpcException("Cryptographic verification failed: $detail")

    class Rejected :
        KirikaRpcException("Pairing request was rejected on the Mac host.")
}

/** Active signed ECDH session held in RAM only (never persisted to disk). */
data class ActiveKirikaSession(
    val sessionIdHex: String,
    val sessionHmacKey32: ByteArray,
    val expiresUnixSecs: Long,
    val clockOffsetSecs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ActiveKirikaSession) return false
        return sessionIdHex == other.sessionIdHex &&
            sessionHmacKey32.contentEquals(other.sessionHmacKey32) &&
            expiresUnixSecs == other.expiresUnixSecs &&
            clockOffsetSecs == other.clockOffsetSecs
    }

    override fun hashCode(): Int {
        var result = sessionIdHex.hashCode()
        result = 31 * result + sessionHmacKey32.contentHashCode()
        result = 31 * result + expiresUnixSecs.hashCode()
        result = 31 * result + clockOffsetSecs.hashCode()
        return result
    }
}

/** Pending pairing state displayed while waiting for Mac approval. */
data class PendingPairingSession(
    val parsed: ParsedKirikaPairingFragment,
    val candidateId: ByteArray,
    val coreIdentityPub: ByteArray,
    val privateKeyRaw32: ByteArray,
    val lockedTier: Int,
    val sas6Digit: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingPairingSession) return false
        return parsed == other.parsed &&
            candidateId.contentEquals(other.candidateId) &&
            coreIdentityPub.contentEquals(other.coreIdentityPub) &&
            privateKeyRaw32.contentEquals(other.privateKeyRaw32) &&
            lockedTier == other.lockedTier &&
            sas6Digit == other.sas6Digit
    }

    override fun hashCode(): Int {
        var result = parsed.hashCode()
        result = 31 * result + candidateId.contentHashCode()
        result = 31 * result + coreIdentityPub.contentHashCode()
        result = 31 * result + privateKeyRaw32.contentHashCode()
        result = 31 * result + lockedTier
        result = 31 * result + sas6Digit.hashCode()
        return result
    }
}

sealed class PairingPollStatus {
    data object Pending : PairingPollStatus()
    data class Approved(val clientId: String, val lockedTier: Int) : PairingPollStatus()
    data object Rejected : PairingPollStatus()
}

/** Outcome of a signed `GET /health` probe during Standby / Gateway Paused recovery. */
sealed class GatewayHealthProbeOutcome {
    data class Online(val status: GatewayHealthStatus) : GatewayHealthProbeOutcome()
    data class Offline(val detail: String) : GatewayHealthProbeOutcome()
    data class Unauthorized(val retryAfterSeconds: Int? = null) : GatewayHealthProbeOutcome()
    data class RateLimited(val retryAfterSeconds: Int, val detail: String = "") : GatewayHealthProbeOutcome()
    data object Unimplemented : GatewayHealthProbeOutcome()
}

/** Terminal reason why a `GET /api/v1/companion/events` SSE stream ended. */
sealed class CompanionSseStreamResult {
    data object Ended : CompanionSseStreamResult()
    data class Unauthorized(val retryAfterSeconds: Int? = null) : CompanionSseStreamResult()
    data class RateLimited(val retryAfterSeconds: Int, val detail: String = "") : CompanionSseStreamResult()
    data object Unimplemented : CompanionSseStreamResult()
    data class HttpError(val code: Int, val detail: String) : CompanionSseStreamResult()
}

/**
 * Native Connect-JSON client for Kirika Core (`AccessService` 3-step pairing & signed ECDH
 * handshake + `NetworkService/SelfRegisterCompanionDevice` + bidirectional Gateway Lifecycle
 * SSE & signed `/health`), wire-identical to iOS `KirikaRpcClient`.
 */
class KirikaRpcClient(
    private val clientFactory: (pinnedFp: String?) -> OkHttpClient = { fp ->
        PinnedGatewayTrustManager.buildHttpClient(fp)
    },
    private val sseReadTimeoutSeconds: Long = DEFAULT_SSE_READ_TIMEOUT_SECONDS,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    /** Keep DNS and sockets on the inspected Wi-Fi, including across default-network changes. */
    fun onNetwork(network: android.net.Network) = KirikaRpcClient(
        clientFactory = { pin ->
            clientFactory(pin).newBuilder()
                .proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false)
                .socketFactory(network.socketFactory)
                .dns(object : okhttp3.Dns {
                    override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
                })
                .build()
        },
        sseReadTimeoutSeconds = sseReadTimeoutSeconds,
        delayFn = delayFn,
    )

    // MARK: - Native 3-Step Pairing (Commit -> Reveal -> Poll)

    suspend fun beginPairing(
        fragment: ParsedKirikaPairingFragment,
        displayName: String,
        requestedPacks: List<String> = listOf("pack.observer_basic"),
    ): PendingPairingSession = withContext(Dispatchers.IO) {
        val expectedTier = fragment.scope.trustTierNum
            ?: throw KirikaRpcException.MalformedResponse("LocalThirdParty scope is not valid over LAN")

        val signingKeyPair = KirikaCrypto.generateP256KeyPair()
        val clientPub65 = signingKeyPair.publicKeyX963_65
        val clientNonce32 = KirikaCrypto.randomBytes(32)
        val canonicalManifest = KirikaCrypto.buildCanonicalManifest(requestedPacks)
        val manifestHash32 = KirikaCrypto.sha256(canonicalManifest)

        val clientCommit = KirikaCrypto.computeClientCommit(
            clientNonce32 = clientNonce32,
            clientPubkey65 = clientPub65,
            manifestHash32 = manifestHash32,
        )
        val clientCodeMac = KirikaCrypto.computeC2SCodeMac(
            pairingCode16 = fragment.pairingCode,
            coreInstanceId16 = fragment.coreInstanceId,
            windowId16 = fragment.windowId,
            scope = fragment.scope,
            targetCertFp32 = fragment.targetCertFp,
            clientCommit32 = clientCommit,
        )

        val submitReq = SubmitPairingReqDto(
            windowId = KirikaCrypto.base64Encode(fragment.windowId),
            displayName = displayName,
            clientCommit = KirikaCrypto.base64Encode(clientCommit),
            clientCodeMac = KirikaCrypto.base64Encode(clientCodeMac),
        )
        val submitBodyBytes = json.encodeToString(submitReq).toByteArray(Charsets.UTF_8)
        val submitRaw = withRateLimitRetry(CompanionRateLimitPolicy.MAX_PAIRING_RATE_LIMIT_RETRIES) {
            postBootstrapJson(
                origin = fragment.hostOrigin,
                pinnedFp = fragment.targetCertFpHex,
                path = "/kirika.control.v1.AccessService/SubmitPairingRequest",
                bodyBytes = submitBodyBytes,
            )
        }
        val submitResp = decodeJson<SubmitPairingRespDto>(submitRaw)

        val candidateId = KirikaCrypto.base64Decode(submitResp.candidateId)
        val coreNonce = KirikaCrypto.base64Decode(submitResp.coreNonce)
        val coreIdentityPub = KirikaCrypto.base64Decode(submitResp.coreIdentityPub)
        val coreCodeMac = KirikaCrypto.base64Decode(submitResp.coreCodeMac)
        if (candidateId == null || candidateId.size != 16 ||
            coreNonce == null || coreNonce.size != 32 ||
            coreIdentityPub == null || coreIdentityPub.size != 65 ||
            coreCodeMac == null || coreCodeMac.size != 32
        ) {
            throw KirikaRpcException.MalformedResponse("Invalid binary field lengths in SubmitPairingRequestResponse")
        }

        val expectedS2C = KirikaCrypto.computeS2CCodeMac(
            pairingCode16 = fragment.pairingCode,
            coreInstanceId16 = fragment.coreInstanceId,
            candidateId16 = candidateId,
            scope = fragment.scope,
            targetCertFp32 = fragment.targetCertFp,
            clientCommit32 = clientCommit,
            coreNonce32 = coreNonce,
            coreIdentityPub65 = coreIdentityPub,
        )
        if (!KirikaCrypto.constantTimeEqual(coreCodeMac, expectedS2C)) {
            throw KirikaRpcException.CryptoMismatch("core_code_mac mismatch")
        }

        val popInput = KirikaCrypto.buildPopInput(
            coreInstanceId16 = fragment.coreInstanceId,
            candidateId16 = candidateId,
            scope = fragment.scope,
            targetCertFp32 = fragment.targetCertFp,
            coreIdentityPub65 = coreIdentityPub,
            clientNonce32 = clientNonce32,
            coreNonce32 = coreNonce,
            clientPubkey65 = clientPub65,
            manifestHash32 = manifestHash32,
        )
        val popSig = KirikaCrypto.signP256Fixed64(
            privateKeyRaw32 = signingKeyPair.privateKeyRaw32,
            message = popInput,
        )
        val expectedSas = KirikaCrypto.computeSAS6Digit(
            coreInstanceId16 = fragment.coreInstanceId,
            candidateId16 = candidateId,
            scope = fragment.scope,
            targetCertFp32 = fragment.targetCertFp,
            coreIdentityPub65 = coreIdentityPub,
            clientNonce32 = clientNonce32,
            coreNonce32 = coreNonce,
            clientPubkey65 = clientPub65,
            manifestHash32 = manifestHash32,
        )

        val revealReq = RevealPairingReqDto(
            reveal = RevealPairingInnerDto(
                candidateId = KirikaCrypto.base64Encode(candidateId),
                clientNonce = KirikaCrypto.base64Encode(clientNonce32),
                clientPubkey = KirikaCrypto.base64Encode(clientPub65),
                canonicalManifest = KirikaCrypto.base64Encode(canonicalManifest),
                popSig = KirikaCrypto.base64Encode(popSig),
            ),
        )
        val revealBodyBytes = json.encodeToString(revealReq).toByteArray(Charsets.UTF_8)
        val revealRaw = withRateLimitRetry(CompanionRateLimitPolicy.MAX_PAIRING_RATE_LIMIT_RETRIES) {
            postBootstrapJson(
                origin = fragment.hostOrigin,
                pinnedFp = fragment.targetCertFpHex,
                path = "/kirika.control.v1.AccessService/ClaimPairingResult",
                bodyBytes = revealBodyBytes,
            )
        }
        val revealResp = decodeJson<RevealPairingRespDto>(revealRaw)
        val serverSas = revealResp.pendingApproval?.sas6digit
            ?: revealResp.pendingApproval?.sas6digitSnake
            ?: ""
        if (serverSas != expectedSas) {
            throw KirikaRpcException.CryptoMismatch("6-digit SAS mismatch (local=$expectedSas, core=$serverSas)")
        }

        PendingPairingSession(
            parsed = fragment,
            candidateId = candidateId,
            coreIdentityPub = coreIdentityPub,
            privateKeyRaw32 = signingKeyPair.privateKeyRaw32,
            lockedTier = expectedTier,
            sas6Digit = expectedSas,
        )
    }

    suspend fun pollPairingOnce(pending: PendingPairingSession): PairingPollStatus =
        withContext(Dispatchers.IO) {
            val raw = withRateLimitRetry(CompanionRateLimitPolicy.MAX_PAIRING_RATE_LIMIT_RETRIES) {
                val pollNonce16 = KirikaCrypto.randomBytes(16)
                val popInput = KirikaCrypto.buildPollPopInput(
                    coreInstanceId16 = pending.parsed.coreInstanceId,
                    candidateId16 = pending.candidateId,
                    pollNonce16 = pollNonce16,
                )
                val sig64 = KirikaCrypto.signP256Fixed64(
                    privateKeyRaw32 = pending.privateKeyRaw32,
                    message = popInput,
                )

                val pollReq = PollPairingReqDto(
                    poll = PollPairingInnerDto(
                        candidateId = KirikaCrypto.base64Encode(pending.candidateId),
                        pollNonce = KirikaCrypto.base64Encode(pollNonce16),
                        pollPopSig = KirikaCrypto.base64Encode(sig64),
                    ),
                )
                postBootstrapJson(
                    origin = pending.parsed.hostOrigin,
                    pinnedFp = pending.parsed.targetCertFpHex,
                    path = "/kirika.control.v1.AccessService/ClaimPairingResult",
                    bodyBytes = json.encodeToString(pollReq).toByteArray(Charsets.UTF_8),
                )
            }
            val resp = decodeJson<PollPairingRespDto>(raw)
            if (resp.rejected == true) {
                return@withContext PairingPollStatus.Rejected
            }
            val approvedClientId = resp.approved?.clientId
            if (!approvedClientId.isNullOrEmpty()) {
                val tier = parseProtoTier(resp.approved.lockedRegistrationTier) ?: pending.lockedTier
                return@withContext PairingPollStatus.Approved(approvedClientId, tier)
            }
            PairingPollStatus.Pending
        }

    // MARK: - Signed ECDH Session Handshake (RAM-Only Session)

    suspend fun performHandshake(
        hostOrigin: String,
        pinnedFp: String?,
        identity: PairedCompanionIdentity,
        privateKeyRaw32: ByteArray,
    ): ActiveKirikaSession = withContext(Dispatchers.IO) {
        val coreId16 = KirikaCrypto.hexDecode(identity.coreInstanceIdHex)
        val corePub65 = KirikaCrypto.hexDecode(identity.coreIdentityPubHex)
        if (coreId16 == null || coreId16.size != 16 || corePub65 == null || corePub65.size != 65) {
            throw KirikaRpcException.MalformedResponse("Stored paired identity has invalid core hex fields")
        }

        val clientNonce16 = KirikaCrypto.randomBytes(16)
        val ephemPair = KirikaCrypto.generateP256KeyPair()

        val chReq = CreateChallengeReqDto(
            clientId = identity.clientId,
            clientNonce = KirikaCrypto.base64Encode(clientNonce16),
            clientEphemPub = KirikaCrypto.base64Encode(ephemPair.publicKeyX963_65),
        )
        val chRaw = postBootstrapJson(
            origin = hostOrigin,
            pinnedFp = pinnedFp,
            path = "/kirika.control.v1.AccessService/CreateAuthChallenge",
            bodyBytes = json.encodeToString(chReq).toByteArray(Charsets.UTF_8),
        )
        val ch = decodeJson<CreateChallengeRespDto>(chRaw)

        val challengeId16 = KirikaCrypto.base64Decode(ch.challengeId)
        val serverNonce32 = KirikaCrypto.base64Decode(ch.serverNonce)
        val serverEphemPub65 = KirikaCrypto.base64Decode(ch.serverEphemPub)
        if (challengeId16 == null || challengeId16.size != 16 ||
            serverNonce32 == null || serverNonce32.size != 32 ||
            serverEphemPub65 == null || serverEphemPub65.size != 65
        ) {
            throw KirikaRpcException.MalformedResponse("Invalid challenge response binary fields")
        }

        val currentTlsTier = if (hostOrigin.lowercase().startsWith("https://")) 2 else 1
        val effectiveTier = parseProtoTier(ch.effectiveTier)
            ?: minOf(identity.registrationTier, currentTlsTier)
        val localNow = System.currentTimeMillis() / 1000L
        val serverNow = ch.serverUnixSecs?.toLongOrNull() ?: localNow
        val clockOffset = serverNow - localNow

        val transcriptHash = KirikaCrypto.computeHandshakeTranscriptHash(
            coreInstanceId16 = coreId16,
            challengeId16 = challengeId16,
            serverNonce32 = serverNonce32,
            clientNonce16 = clientNonce16,
            serverEphemPub65 = serverEphemPub65,
            clientEphemPub65 = ephemPair.publicKeyX963_65,
            clientId = identity.clientId,
            pairingGeneration = identity.pairingGeneration,
            registrationTier = identity.registrationTier,
            currentTlsTier = currentTlsTier,
            effectiveTier = effectiveTier,
        )

        val clientSig = KirikaCrypto.signP256Fixed64(
            privateKeyRaw32 = privateKeyRaw32,
            message = transcriptHash,
        )

        val verifyReq = VerifyChallengeReqDto(
            challengeId = KirikaCrypto.base64Encode(challengeId16),
            clientSig = KirikaCrypto.base64Encode(clientSig),
        )
        val verRaw = postBootstrapJson(
            origin = hostOrigin,
            pinnedFp = pinnedFp,
            path = "/kirika.control.v1.AccessService/VerifyAuthChallenge",
            bodyBytes = json.encodeToString(verifyReq).toByteArray(Charsets.UTF_8),
        )
        val ver = decodeJson<VerifyChallengeRespDto>(verRaw)

        val sessionId32 = KirikaCrypto.base64Decode(ver.sessionId)
        val serverSig64 = KirikaCrypto.base64Decode(ver.serverSig)
        val expires = ver.expiresUnixSecs.toLongOrNull()
        if (sessionId32 == null || sessionId32.size != 32 ||
            serverSig64 == null || serverSig64.size != 64 ||
            expires == null || expires <= 0L
        ) {
            throw KirikaRpcException.MalformedResponse("Invalid VerifyAuthChallengeResponse fields")
        }

        val verifiedTier = parseProtoTier(ver.effectiveTier) ?: effectiveTier
        val s2cInput = KirikaCrypto.buildHandshakeS2CInput(
            transcriptHash32 = transcriptHash,
            sessionId32 = sessionId32,
            expiresUnixSecs = expires,
            effectiveTier = verifiedTier,
        )
        val serverValid = KirikaCrypto.verifyP256Fixed64(
            publicKeyX963_65 = corePub65,
            message = s2cInput,
            signature64 = serverSig64,
        )
        if (!serverValid) {
            throw KirikaRpcException.CryptoMismatch("Invalid Core handshake server_sig")
        }

        val sharedSecret = KirikaCrypto.ecdhAgreeP256(
            privateKeyRaw32 = ephemPair.privateKeyRaw32,
            peerPublicKeyX963_65 = serverEphemPub65,
        )
        val hmacKey = KirikaCrypto.deriveSessionHmacKey(
            sharedSecret32 = sharedSecret,
            serverNonce32 = serverNonce32,
            clientNonce16 = clientNonce16,
            transcriptHash32 = transcriptHash,
            sessionId32 = sessionId32,
        )

        ActiveKirikaSession(
            sessionIdHex = ver.sessionIdHex.lowercase(),
            sessionHmacKey32 = hmacKey,
            expiresUnixSecs = expires,
            clockOffsetSecs = clockOffset,
        )
    }

    // MARK: - SelfRegisterCompanionDevice RPC

    suspend fun selfRegisterCompanionDevice(
        hostOrigin: String,
        pinnedFp: String?,
        session: ActiveKirikaSession,
        request: SelfRegisterCompanionDeviceRequestDto,
    ): SelfRegisterCompanionDeviceResponseDto = withContext(Dispatchers.IO) {
        val bodyBytes = json.encodeToString(request).toByteArray(Charsets.UTF_8)
        val raw = postSignedJson(
            origin = hostOrigin,
            pinnedFp = pinnedFp,
            session = session,
            path = "/kirika.control.v1.NetworkService/SelfRegisterCompanionDevice",
            bodyBytes = bodyBytes,
        )
        decodeJson(raw)
    }

    // MARK: - Ending This Phone's Own Pairing

    /**
     * Asks Core to end the pairing of [identity], which must be the caller's own. A Core without
     * support for that answers with an error.
     */
    suspend fun revokeOwnPairing(
        hostOrigin: String,
        pinnedFp: String,
        identity: PairedCompanionIdentity,
        privateKeyRaw32: ByteArray,
    ) {
        val session = performHandshake(hostOrigin, pinnedFp, identity, privateKeyRaw32)
        val request = RevokeClientReqDto(clientId = identity.clientId, reason = "Ended by Shirabe Linker")
        withContext(Dispatchers.IO) {
            postSignedJson(
                origin = hostOrigin,
                pinnedFp = pinnedFp,
                session = session,
                path = "/kirika.control.v1.AccessService/RevokeClient",
                bodyBytes = json.encodeToString(request).toByteArray(Charsets.UTF_8),
            )
        }
    }

    // MARK: - Bidirectional Gateway Lifecycle SSE & Signed Health Probe

    /**
     * Probes signed `GET /health` using the active P-256 session (`kirika-req-v1` over `GET`,
     * empty query/Content-Type/timeout/body, NO MASQUE bearer token) and the exact same TLS pin.
     */
    suspend fun probeGatewayHealth(
        hostOrigin: String,
        pinnedFp: String?,
        session: ActiveKirikaSession,
        healthPath: String = DEFAULT_GATEWAY_HEALTH_PATH,
    ): GatewayHealthProbeOutcome = withContext(Dispatchers.IO) {
        val canonicalPath = sanitizeCompanionEventsPath(healthPath)
        val req = buildSignedGetRequest(
            origin = hostOrigin,
            session = session,
            path = canonicalPath,
            acceptHeader = "application/json",
        )
        val client = clientFactory(pinnedFp)
        val call = client.newCall(req)
        try {
            call.cancellable { resp ->
                val text = resp.body?.string().orEmpty()
                when {
                    resp.code == 401 -> GatewayHealthProbeOutcome.Unauthorized(
                        retryAfterSeconds = CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds(
                            resp.header("Retry-After"),
                        ),
                    )
                    resp.code == 429 -> GatewayHealthProbeOutcome.RateLimited(
                        retryAfterSeconds = CompanionRateLimitPolicy.parseRetryAfterSeconds(
                            resp.header("Retry-After"),
                        ),
                        detail = text.take(140),
                    )
                    resp.code == 404 || resp.code == 501 -> GatewayHealthProbeOutcome.Unimplemented
                    resp.isSuccessful -> {
                        val parsed = GatewayHealthParser.parseHttp200Body(text)
                        if (parsed.online) {
                            GatewayHealthProbeOutcome.Online(parsed)
                        } else {
                            GatewayHealthProbeOutcome.Offline("Gateway reports offline")
                        }
                    }
                    else -> GatewayHealthProbeOutcome.Offline("HTTP ${resp.code}: ${text.take(140)}")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("Health probe cancelled", e)
            }
            if (e is javax.net.ssl.SSLException) throw e
            GatewayHealthProbeOutcome.Offline(e.message?.take(140) ?: e.javaClass.simpleName)
        }
    }

    /**
     * Subscribes to signed `GET /api/v1/companion/events` (or [eventsPath]) using `kirika-req-v1`
     * over `GET` (empty query/Content-Type/timeout/body, NO MASQUE bearer token) and the exact
     * same TLS pin. Dispatches parsed SSE events to [onEvent] until the stream closes or is
     * cancelled. Cleanly ignores `: keepalive` comments every 10s.
     */
    suspend fun streamCompanionEvents(
        hostOrigin: String,
        pinnedFp: String?,
        session: ActiveKirikaSession,
        eventsPath: String = DEFAULT_COMPANION_EVENTS_PATH,
        onConnected: suspend () -> Unit = {},
        onEvent: suspend (CompanionGatewaySseEvent) -> Unit,
    ): CompanionSseStreamResult = withContext(Dispatchers.IO) {
        val canonicalPath = sanitizeCompanionEventsPath(eventsPath)
        val req = buildSignedGetRequest(
            origin = hostOrigin,
            session = session,
            path = canonicalPath,
            acceptHeader = "text/event-stream",
            cacheControlHeader = "no-cache",
        )
        val sseClient = clientFactory(pinnedFp)
            .newBuilder()
            .readTimeout(sseReadTimeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(0L, TimeUnit.MILLISECONDS)
            .build()
        val call = sseClient.newCall(req)
        try {
            call.cancellable { resp ->
                when {
                    resp.code == 401 -> return@cancellable CompanionSseStreamResult.Unauthorized(
                        retryAfterSeconds = CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds(
                            resp.header("Retry-After"),
                        ),
                    )
                    resp.code == 429 -> {
                        val snippet = runCatching { resp.body?.string().orEmpty().take(240) }.getOrDefault("")
                        return@cancellable CompanionSseStreamResult.RateLimited(
                            retryAfterSeconds = CompanionRateLimitPolicy.parseRetryAfterSeconds(
                                resp.header("Retry-After"),
                            ),
                            detail = snippet,
                        )
                    }
                    resp.code == 404 || resp.code == 501 -> return@cancellable CompanionSseStreamResult.Unimplemented
                    !resp.isSuccessful -> {
                        val snippet = runCatching { resp.body?.string().orEmpty().take(240) }.getOrDefault("")
                        return@cancellable CompanionSseStreamResult.HttpError(resp.code, snippet)
                    }
                }

                onConnected()
                val source = resp.body?.source() ?: return@cancellable CompanionSseStreamResult.Ended
                val parser = CompanionSseParser()
                while (currentCoroutineContext().isActive) {
                    val line = source.readUtf8Line() ?: break
                    val event = parser.feedLine(line)
                    if (event != null) {
                        onEvent(event)
                        if (event is CompanionGatewaySseEvent.GatewayGoingOffline &&
                            (!event.keepStream || event.reason.wipesPairingCredentials)
                        ) break
                    }
                }
                CompanionSseStreamResult.Ended
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("SSE stream cancelled", e)
            }
            throw e
        }
    }

    // MARK: - Gateway CA Certificate Download

    suspend fun downloadCertificateBytes(url: String, pinnedFp: String?): ByteArray =
        withContext(Dispatchers.IO) {
            val client = clientFactory(pinnedFp)
            val req = try {
                Request.Builder().url(url).get().build()
            } catch (_: IllegalArgumentException) {
                throw KirikaRpcException.InvalidEndpoint()
            }
            client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    val snippet = bytes.toString(Charsets.UTF_8).take(240)
                    if (resp.code == 429) {
                        val retryAfter = CompanionRateLimitPolicy.parseRetryAfterSeconds(resp.header("Retry-After"))
                        throw KirikaRpcException.RateLimited(retryAfter, snippet)
                    }
                    throw KirikaRpcException.HttpStatus(resp.code, snippet)
                }
                if (bytes.isEmpty()) {
                    throw KirikaRpcException.MalformedResponse("Empty certificate response")
                }
                bytes
            }
        }

    // MARK: - Transport Helpers

    private suspend fun postBootstrapJson(
        origin: String,
        pinnedFp: String?,
        path: String,
        bodyBytes: ByteArray,
    ): String {
        val req = try {
            Request.Builder()
                .url(origin.trimEnd('/') + path)
                .header("Content-Type", "application/json")
                .header("Connect-Protocol-Version", "1")
                .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (_: IllegalArgumentException) {
            throw KirikaRpcException.InvalidEndpoint()
        }
        return executeJson(req, pinnedFp)
    }

    private suspend fun postSignedJson(
        origin: String,
        pinnedFp: String?,
        session: ActiveKirikaSession,
        path: String,
        bodyBytes: ByteArray,
    ): String {
        val nowSecs = (System.currentTimeMillis() / 1000L) + session.clockOffsetSecs
        val ts = nowSecs.coerceAtLeast(0L).toString()
        val nonceHex = KirikaCrypto.hexEncode(KirikaCrypto.randomBytes(16))
        val authHeader = KirikaCrypto.formatAuthorizationHeader(
            sessionHmacKey32 = session.sessionHmacKey32,
            sidHexLower = session.sessionIdHex,
            httpMethodUpper = "POST",
            canonicalRoutedPath = path,
            canonicalContentType = "application/json",
            connectProtocolVersion = "1",
            tsAsciiDecimal = ts,
            nonceHexLower = nonceHex,
            rawBodyBytes = bodyBytes,
        )
        val req = try {
            Request.Builder()
                .url(origin.trimEnd('/') + path)
                .header("Content-Type", "application/json")
                .header("Connect-Protocol-Version", "1")
                .header("Authorization", authHeader)
                .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (_: IllegalArgumentException) {
            throw KirikaRpcException.InvalidEndpoint()
        }
        return executeJson(req, pinnedFp)
    }

    private fun buildSignedGetRequest(
        origin: String,
        session: ActiveKirikaSession,
        path: String,
        acceptHeader: String,
        cacheControlHeader: String? = null,
    ): Request {
        val nowSecs = (System.currentTimeMillis() / 1000L) + session.clockOffsetSecs
        val ts = nowSecs.coerceAtLeast(0L).toString()
        val nonceHex = KirikaCrypto.hexEncode(KirikaCrypto.randomBytes(16))
        val authHeader = KirikaCrypto.formatSignedGetAuthorizationHeader(
            sessionHmacKey32 = session.sessionHmacKey32,
            sidHexLower = session.sessionIdHex,
            canonicalRoutedPath = path,
            tsAsciiDecimal = ts,
            nonceHexLower = nonceHex,
        )
        return try {
            val builder = Request.Builder()
                .url(origin.trimEnd('/') + path)
                .header("Connect-Protocol-Version", "1")
                .header("Authorization", authHeader)
                .header("Accept", acceptHeader)
                .get()
            if (cacheControlHeader != null) {
                builder.header("Cache-Control", cacheControlHeader)
            }
            builder.build()
        } catch (_: IllegalArgumentException) {
            throw KirikaRpcException.InvalidEndpoint()
        }
    }

    // A normal Job completion handler fires only after a blocking read returns. This child
    // cancels the socket as soon as its parent is cancelled, even during an idle SSE read.
    private suspend fun <T> Call.cancellable(block: suspend (okhttp3.Response) -> T): T = coroutineScope {
        ensureActive()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                this@cancellable.cancel()
            }
        }
        try {
            execute().use { block(it) }
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun executeJson(request: Request, pinnedFp: String?): String {
        val client = clientFactory(pinnedFp)
        return client.newCall(request).cancellable { resp ->
            val text = resp.body?.string().orEmpty()
            if (resp.code == 401) {
                val retryAfter = CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds(resp.header("Retry-After"))
                throw KirikaRpcException.Unauthorized(text.take(240), retryAfter)
            }
            if (resp.code == 429) {
                val retryAfter = CompanionRateLimitPolicy.parseRetryAfterSeconds(resp.header("Retry-After"))
                throw KirikaRpcException.RateLimited(retryAfter, text.take(240))
            }
            if (resp.code == 404 || resp.code == 501) {
                throw KirikaRpcException.Unimplemented()
            }
            if (!resp.isSuccessful) {
                if (text.contains("\"unimplemented\"")) {
                    throw KirikaRpcException.Unimplemented()
                }
                if (text.contains("\"unauthenticated\"")) {
                    val retryAfter = CompanionRateLimitPolicy.parseOptionalRetryAfterSeconds(resp.header("Retry-After"))
                    throw KirikaRpcException.Unauthorized(text.take(240), retryAfter)
                }
                if (text.contains("\"resource_exhausted\"")) {
                    val retryAfter = CompanionRateLimitPolicy.parseRetryAfterSeconds(resp.header("Retry-After"))
                    throw KirikaRpcException.RateLimited(retryAfter, text.take(240))
                }
                throw KirikaRpcException.HttpStatus(resp.code, text.take(240))
            }
            text
        }
    }

    private suspend fun <T> withRateLimitRetry(
        maxRetries: Int,
        block: suspend () -> T,
    ): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (rl: KirikaRpcException.RateLimited) {
                if (attempt >= maxRetries) {
                    throw rl
                }
                attempt += 1
                currentCoroutineContext().ensureActive()
                val waitMs = CompanionRateLimitPolicy.clampRetryAfterSeconds(rl.retryAfterSeconds).toLong() * 1_000L
                delayFn(waitMs)
                currentCoroutineContext().ensureActive()
            }
        }
    }

    private inline fun <reified T> decodeJson(raw: String): T =
        try {
            json.decodeFromString(raw)
        } catch (e: Exception) {
            throw KirikaRpcException.MalformedResponse(e.message ?: "JSON decode error")
        }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        const val DEFAULT_SSE_READ_TIMEOUT_SECONDS: Long = 35L

        fun parseProtoTier(raw: String?): Int? {
            if (raw == null) return null
            if (raw.contains("LAN_HTTPS") || raw == "2") return 2
            if (raw.contains("PLAIN_HTTP") || raw == "1") return 1
            return null
        }
    }

    // Internal Connect-JSON wire DTOs
    @Serializable
    private data class SubmitPairingReqDto(
        val windowId: String,
        val displayName: String,
        val clientCommit: String,
        val clientCodeMac: String,
    )

    @Serializable
    private data class SubmitPairingRespDto(
        val candidateId: String,
        val coreNonce: String,
        val coreIdentityPub: String,
        val lockedRegistrationTier: String? = null,
        val coreCodeMac: String,
    )

    @Serializable
    private data class RevealPairingInnerDto(
        val candidateId: String,
        val clientNonce: String,
        val clientPubkey: String,
        val canonicalManifest: String,
        val popSig: String,
    )

    @Serializable
    private data class RevealPairingReqDto(val reveal: RevealPairingInnerDto)

    @Serializable
    private data class PendingApprovalInnerDto(
        val sas6digit: String? = null,
        @SerialName("sas_6digit")
        val sas6digitSnake: String? = null,
    )

    @Serializable
    private data class RevealPairingRespDto(val pendingApproval: PendingApprovalInnerDto? = null)

    @Serializable
    private data class PollPairingInnerDto(
        val candidateId: String,
        val pollNonce: String,
        val pollPopSig: String,
    )

    @Serializable
    private data class PollPairingReqDto(val poll: PollPairingInnerDto)

    @Serializable
    private data class ApprovedInnerDto(
        val clientId: String? = null,
        val lockedRegistrationTier: String? = null,
    )

    @Serializable
    private data class PollPairingRespDto(
        val pendingApproval: PendingApprovalInnerDto? = null,
        val approved: ApprovedInnerDto? = null,
        val rejected: Boolean? = null,
    )

    @Serializable
    private data class RevokeClientReqDto(
        val clientId: String,
        val reason: String,
    )

    @Serializable
    private data class CreateChallengeReqDto(
        val clientId: String,
        val clientNonce: String,
        val clientEphemPub: String,
    )

    @Serializable
    private data class CreateChallengeRespDto(
        val challengeId: String,
        val serverNonce: String,
        val serverEphemPub: String,
        val effectiveTier: String? = null,
        val serverUnixSecs: String? = null,
    )

    @Serializable
    private data class VerifyChallengeReqDto(
        val challengeId: String,
        val clientSig: String,
    )

    @Serializable
    private data class VerifyChallengeRespDto(
        val sessionId: String,
        val sessionIdHex: String,
        val expiresUnixSecs: String,
        val effectiveTier: String? = null,
        val serverSig: String,
    )
}
