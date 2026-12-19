package network.shirabe.linker.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

sealed class KirikaCryptoException(message: String) : Exception(message) {
    class InvalidByteLength(field: String, expected: Int, actual: Int) :
        KirikaCryptoException("Invalid $field length: expected $expected bytes, got $actual.")

    class InvalidPublicKey :
        KirikaCryptoException("Invalid uncompressed 65-byte P-256 public key.")

    class InvalidPairingFragment :
        KirikaCryptoException("Invalid Shirabe pairing fragment (#v=1&cid=...&wid=...&code=...&scope=...&fp=...).")

    class InvalidEncoding(detail: String = "Failed to decode base64/hex field.") :
        KirikaCryptoException(detail)
}

enum class KirikaPairingScope(
    val wireValue: String,
    val canonicalByte: Byte,
    val trustTierNum: Int?,
) {
    LOCAL("local", 0, null),
    REMOTE_T3("remote-t3", 1, 1),
    REMOTE_T2("remote-t2", 2, 2);

    companion object {
        fun fromWireValue(raw: String): KirikaPairingScope? =
            entries.firstOrNull { it.wireValue == raw }
    }
}

data class ParsedKirikaPairingFragment(
    val hostOrigin: String,
    val coreInstanceId: ByteArray,     // 16 bytes
    val coreInstanceIdHex: String,     // 32 lower hex
    val windowId: ByteArray,           // 16 bytes
    val windowIdHex: String,           // 32 lower hex
    val pairingCode: ByteArray,        // 16 bytes
    val scope: KirikaPairingScope,
    val targetCertFp: ByteArray,       // 32 bytes
    val targetCertFpHex: String,       // 64 lower hex
    val suggestedSsid: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedKirikaPairingFragment) return false
        return hostOrigin == other.hostOrigin &&
            coreInstanceId.contentEquals(other.coreInstanceId) &&
            coreInstanceIdHex == other.coreInstanceIdHex &&
            windowId.contentEquals(other.windowId) &&
            windowIdHex == other.windowIdHex &&
            pairingCode.contentEquals(other.pairingCode) &&
            scope == other.scope &&
            targetCertFp.contentEquals(other.targetCertFp) &&
            targetCertFpHex == other.targetCertFpHex &&
            suggestedSsid == other.suggestedSsid
    }

    override fun hashCode(): Int {
        var result = hostOrigin.hashCode()
        result = 31 * result + coreInstanceId.contentHashCode()
        result = 31 * result + windowId.contentHashCode()
        result = 31 * result + pairingCode.contentHashCode()
        result = 31 * result + scope.hashCode()
        result = 31 * result + targetCertFp.contentHashCode()
        result = 31 * result + (suggestedSsid?.hashCode() ?: 0)
        return result
    }

    companion object {
        @Throws(KirikaCryptoException::class)
        fun parse(rawUrl: String): ParsedKirikaPairingFragment {
            val trimmed = rawUrl.trim()
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                throw KirikaCryptoException.InvalidPairingFragment()
            }
            val scheme = uri.scheme?.lowercase()
            val normalizedPath = uri.path?.trimEnd('/')?.lowercase().orEmpty()
            val originScheme = when {
                scheme == "https" || scheme == "http" -> scheme
                (scheme == "shirabe-linker" || scheme == "shirabe-companion") && normalizedPath == "/pair" -> "https"
                else -> throw KirikaCryptoException.InvalidPairingFragment()
            }
            val host = uri.host
            val rawFragment = uri.rawFragment
            if (host.isNullOrEmpty() || rawFragment.isNullOrEmpty()) {
                throw KirikaCryptoException.InvalidPairingFragment()
            }
            if (uri.port != -1 && uri.port !in 1..65535) {
                throw KirikaCryptoException.InvalidPairingFragment()
            }

            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val formattedHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
            val origin = "$originScheme://$formattedHost$portPart"

            val params = LinkedHashMap<String, String>()
            for (part in rawFragment.split('&')) {
                if (part.isEmpty()) continue
                val eqIdx = part.indexOf('=')
                if (eqIdx <= 0) continue
                val key = percentDecode(part.substring(0, eqIdx))
                val value = percentDecode(part.substring(eqIdx + 1))
                if (params.containsKey(key)) {
                    throw KirikaCryptoException.InvalidPairingFragment()
                }
                params[key] = value
            }

            if (params["v"] != "1") {
                throw KirikaCryptoException.InvalidPairingFragment()
            }
            val cidHex = params["cid"]?.lowercase()
            val widHex = params["wid"]?.lowercase()
            val codeStr = params["code"]
            val scopeStr = params["scope"]
            val fpHex = params["fp"]?.lowercase()
            val suggestedSsid = sanitizeSuggestedSsid(params["ssid"])

            val scope = scopeStr?.let { KirikaPairingScope.fromWireValue(it) }
            if (cidHex == null || cidHex.length != 32 ||
                widHex == null || widHex.length != 32 ||
                codeStr == null || codeStr.length != 22 ||
                scope == null ||
                fpHex == null || fpHex.length != 64
            ) {
                throw KirikaCryptoException.InvalidPairingFragment()
            }

            val cidBytes = KirikaCrypto.hexDecode(cidHex)
            val widBytes = KirikaCrypto.hexDecode(widHex)
            val fpBytes = KirikaCrypto.hexDecode(fpHex)
            val codeBytes = KirikaCrypto.base64UrlDecode(codeStr)
            if (cidBytes == null || cidBytes.size != 16 ||
                widBytes == null || widBytes.size != 16 ||
                fpBytes == null || fpBytes.size != 32 ||
                codeBytes == null || codeBytes.size != 16
            ) {
                throw KirikaCryptoException.InvalidPairingFragment()
            }

            if ((scope == KirikaPairingScope.LOCAL || scope == KirikaPairingScope.REMOTE_T3) &&
                fpBytes.any { it != 0.toByte() }
            ) {
                throw KirikaCryptoException.InvalidPairingFragment()
            }

            return ParsedKirikaPairingFragment(
                hostOrigin = origin,
                coreInstanceId = cidBytes,
                coreInstanceIdHex = cidHex,
                windowId = widBytes,
                windowIdHex = widHex,
                pairingCode = codeBytes,
                scope = scope,
                targetCertFp = fpBytes,
                targetCertFpHex = fpHex,
                suggestedSsid = suggestedSsid,
            )
        }

        internal fun sanitizeSuggestedSsid(raw: String?): String? {
            val clean = raw?.trim() ?: return null
            if (clean.isEmpty() || clean.length > 64) return null
            if (clean.any { Character.isISOControl(it) }) return null
            return clean
        }

        internal fun percentDecode(input: String): String {
            if (!input.contains('%')) return input
            val out = ByteArrayOutputStream(input.length)
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%' && i + 2 < input.length) {
                    val hi = Character.digit(input[i + 1], 16)
                    val lo = Character.digit(input[i + 2], 16)
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                val bytes = c.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i += 1
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}

data class P256KeyPair(
    val privateKeyRaw32: ByteArray,
    val publicKeyX963_65: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is P256KeyPair) return false
        return privateKeyRaw32.contentEquals(other.privateKeyRaw32) &&
            publicKeyX963_65.contentEquals(other.publicKeyX963_65)
    }

    override fun hashCode(): Int =
        31 * privateKeyRaw32.contentHashCode() + publicKeyX963_65.contentHashCode()
}

/**
 * Wire-exact Kotlin/JCA implementation of Kirika Core's pairing, signed ECDH session
 * handshake, and `Kirika-HMAC-v1` per-request authentication (matching iOS `KirikaCrypto.swift`,
 * Kirika Core `controller_auth`, and WebUI `heliosphere-web`).
 */
object KirikaCrypto {
    const val CANONICAL_CALLER_DOMAIN_REMOTE_CLIENT: Int = 2
    const val AUTH_SCHEME_PREFIX: String = "Kirika-HMAC-v1 "

    private val domainPairCommit = "kirika-pair-commit-v1".toByteArray(Charsets.UTF_8)
    private val domainPairC2S = "kirika-pair-c2s-v1".toByteArray(Charsets.UTF_8)
    private val domainPairS2C = "kirika-pair-s2c-v1".toByteArray(Charsets.UTF_8)
    private val domainPairPop = "kirika-pair-pop-v1".toByteArray(Charsets.UTF_8)
    private val domainPairSas = "kirika-pair-sas-v1".toByteArray(Charsets.UTF_8)
    private val domainPairPoll = "kirika-pair-poll-v1".toByteArray(Charsets.UTF_8)
    private val domainSessionTranscript = "kirika-session-v1".toByteArray(Charsets.UTF_8)
    private val domainReqHmacInfo = "kirika-req-hmac-v1".toByteArray(Charsets.UTF_8)
    private val domainHandshakeS2C = "kirika-handshake-s2c-v1".toByteArray(Charsets.UTF_8)

    private val secureRandom = SecureRandom()

    private val p256Params: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, message: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(message)
    }

    fun hkdfSha256(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        outputByteCount: Int = 32,
    ): ByteArray {
        require(outputByteCount in 1..(255 * 32)) { "Invalid HKDF output length: $outputByteCount" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(key = effectiveSalt, message = ikm)

        val out = ByteArray(outputByteCount)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < outputByteCount) {
            val blockInput = ByteArrayOutputStream(t.size + info.size + 1).apply {
                write(t)
                write(info)
                write(counter)
            }.toByteArray()
            t = hmacSha256(key = prk, message = blockInput)
            val copyLen = minOf(t.size, outputByteCount - offset)
            System.arraycopy(t, 0, out, offset, copyLen)
            offset += copyLen
            counter += 1
        }
        return out
    }

    fun randomBytes(count: Int): ByteArray =
        ByteArray(count).also { secureRandom.nextBytes(it) }

    fun constantTimeEqual(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    // MARK: - Pairing Primitives

    fun buildCanonicalManifest(packs: List<String>): ByteArray =
        "packs=${packs.joinToString(",")}\nversion=1\n".toByteArray(Charsets.UTF_8)

    @Throws(KirikaCryptoException::class)
    fun computeClientCommit(
        clientNonce32: ByteArray,
        clientPubkey65: ByteArray,
        manifestHash32: ByteArray,
    ): ByteArray {
        assertLength(clientNonce32, 32, "clientNonce")
        assertLength(clientPubkey65, 65, "clientPubkey")
        assertLength(manifestHash32, 32, "manifestHash")
        val buf = ByteArrayOutputStream().apply {
            write(domainPairCommit)
            write(clientNonce32)
            write(clientPubkey65)
            write(manifestHash32)
        }.toByteArray()
        return sha256(buf)
    }

    @Throws(KirikaCryptoException::class)
    fun computeC2SCodeMac(
        pairingCode16: ByteArray,
        coreInstanceId16: ByteArray,
        windowId16: ByteArray,
        scope: KirikaPairingScope,
        targetCertFp32: ByteArray,
        clientCommit32: ByteArray,
    ): ByteArray {
        assertLength(pairingCode16, 16, "pairingCode")
        assertLength(coreInstanceId16, 16, "coreInstanceId")
        assertLength(windowId16, 16, "windowId")
        assertLength(targetCertFp32, 32, "targetCertFp")
        assertLength(clientCommit32, 32, "clientCommit")
        val msg = ByteArrayOutputStream().apply {
            write(domainPairC2S)
            write(coreInstanceId16)
            write(windowId16)
            write(scope.canonicalByte.toInt() and 0xFF)
            write(targetCertFp32)
            write(clientCommit32)
        }.toByteArray()
        return hmacSha256(key = pairingCode16, message = msg)
    }

    @Throws(KirikaCryptoException::class)
    fun computeS2CCodeMac(
        pairingCode16: ByteArray,
        coreInstanceId16: ByteArray,
        candidateId16: ByteArray,
        scope: KirikaPairingScope,
        targetCertFp32: ByteArray,
        clientCommit32: ByteArray,
        coreNonce32: ByteArray,
        coreIdentityPub65: ByteArray,
    ): ByteArray {
        assertLength(pairingCode16, 16, "pairingCode")
        assertLength(coreInstanceId16, 16, "coreInstanceId")
        assertLength(candidateId16, 16, "candidateId")
        assertLength(targetCertFp32, 32, "targetCertFp")
        assertLength(clientCommit32, 32, "clientCommit")
        assertLength(coreNonce32, 32, "coreNonce")
        assertLength(coreIdentityPub65, 65, "coreIdentityPub")
        val msg = ByteArrayOutputStream().apply {
            write(domainPairS2C)
            write(coreInstanceId16)
            write(candidateId16)
            write(scope.canonicalByte.toInt() and 0xFF)
            write(targetCertFp32)
            write(clientCommit32)
            write(coreNonce32)
            write(coreIdentityPub65)
        }.toByteArray()
        return hmacSha256(key = pairingCode16, message = msg)
    }

    @Throws(KirikaCryptoException::class)
    fun buildPopInput(
        coreInstanceId16: ByteArray,
        candidateId16: ByteArray,
        scope: KirikaPairingScope,
        targetCertFp32: ByteArray,
        coreIdentityPub65: ByteArray,
        clientNonce32: ByteArray,
        coreNonce32: ByteArray,
        clientPubkey65: ByteArray,
        manifestHash32: ByteArray,
    ): ByteArray {
        assertLength(coreInstanceId16, 16, "coreInstanceId")
        assertLength(candidateId16, 16, "candidateId")
        assertLength(targetCertFp32, 32, "targetCertFp")
        assertLength(coreIdentityPub65, 65, "coreIdentityPub")
        assertLength(clientNonce32, 32, "clientNonce")
        assertLength(coreNonce32, 32, "coreNonce")
        assertLength(clientPubkey65, 65, "clientPubkey")
        assertLength(manifestHash32, 32, "manifestHash")
        return ByteArrayOutputStream().apply {
            write(domainPairPop)
            write(coreInstanceId16)
            write(candidateId16)
            write(scope.canonicalByte.toInt() and 0xFF)
            write(targetCertFp32)
            write(coreIdentityPub65)
            write(clientNonce32)
            write(coreNonce32)
            write(clientPubkey65)
            write(manifestHash32)
        }.toByteArray()
    }

    @Throws(KirikaCryptoException::class)
    fun buildPollPopInput(
        coreInstanceId16: ByteArray,
        candidateId16: ByteArray,
        pollNonce16: ByteArray,
    ): ByteArray {
        assertLength(coreInstanceId16, 16, "coreInstanceId")
        assertLength(candidateId16, 16, "candidateId")
        assertLength(pollNonce16, 16, "pollNonce")
        return ByteArrayOutputStream().apply {
            write(domainPairPoll)
            write(coreInstanceId16)
            write(candidateId16)
            write(pollNonce16)
        }.toByteArray()
    }

    @Throws(KirikaCryptoException::class)
    fun computeSAS6Digit(
        coreInstanceId16: ByteArray,
        candidateId16: ByteArray,
        scope: KirikaPairingScope,
        targetCertFp32: ByteArray,
        coreIdentityPub65: ByteArray,
        clientNonce32: ByteArray,
        coreNonce32: ByteArray,
        clientPubkey65: ByteArray,
        manifestHash32: ByteArray,
    ): String {
        assertLength(coreInstanceId16, 16, "coreInstanceId")
        assertLength(candidateId16, 16, "candidateId")
        assertLength(targetCertFp32, 32, "targetCertFp")
        assertLength(coreIdentityPub65, 65, "coreIdentityPub")
        assertLength(clientNonce32, 32, "clientNonce")
        assertLength(coreNonce32, 32, "coreNonce")
        assertLength(clientPubkey65, 65, "clientPubkey")
        assertLength(manifestHash32, 32, "manifestHash")

        val key = ByteArrayOutputStream(64).apply {
            write(clientNonce32)
            write(coreNonce32)
        }.toByteArray()

        val msg = ByteArrayOutputStream().apply {
            write(domainPairSas)
            write(coreInstanceId16)
            write(candidateId16)
            write(scope.canonicalByte.toInt() and 0xFF)
            write(targetCertFp32)
            write(coreIdentityPub65)
            write(clientPubkey65)
            write(manifestHash32)
        }.toByteArray()

        val tag = hmacSha256(key = key, message = msg)
        val raw32 = ((tag[0].toLong() and 0xFFL) shl 24) or
            ((tag[1].toLong() and 0xFFL) shl 16) or
            ((tag[2].toLong() and 0xFFL) shl 8) or
            (tag[3].toLong() and 0xFFL)
        val num = (raw32 and 0x7FFF_FFFFL) % 1_000_000L
        return num.toString().padStart(6, '0')
    }

    // MARK: - Signed ECDH Session Handshake

    @Throws(KirikaCryptoException::class)
    fun computeHandshakeTranscriptHash(
        coreInstanceId16: ByteArray,
        challengeId16: ByteArray,
        serverNonce32: ByteArray,
        clientNonce16: ByteArray,
        serverEphemPub65: ByteArray,
        clientEphemPub65: ByteArray,
        clientId: String,
        pairingGeneration: Long,
        callerDomain: Int = CANONICAL_CALLER_DOMAIN_REMOTE_CLIENT,
        registrationTier: Int,
        currentTlsTier: Int,
        effectiveTier: Int,
    ): ByteArray {
        assertLength(coreInstanceId16, 16, "coreInstanceId")
        assertLength(challengeId16, 16, "challengeId")
        assertLength(serverNonce32, 32, "serverNonce")
        assertLength(clientNonce16, 16, "clientNonce")
        assertLength(serverEphemPub65, 65, "serverEphemPub")
        assertLength(clientEphemPub65, 65, "clientEphemPub")

        val cidBytes = clientId.toByteArray(Charsets.UTF_8)
        val buf = ByteArrayOutputStream().apply {
            write(domainSessionTranscript)
            write(coreInstanceId16)
            write(challengeId16)
            write(serverNonce32)
            write(clientNonce16)
            write(serverEphemPub65)
            write(clientEphemPub65)
            writeUint16BE(cidBytes.size)
            write(cidBytes)
            writeUint64BE(pairingGeneration)
            write(callerDomain and 0xFF)
            write(registrationTier and 0xFF)
            write(currentTlsTier and 0xFF)
            write(effectiveTier and 0xFF)
        }.toByteArray()
        return sha256(buf)
    }

    @Throws(KirikaCryptoException::class)
    fun buildHandshakeS2CInput(
        transcriptHash32: ByteArray,
        sessionId32: ByteArray,
        expiresUnixSecs: Long,
        effectiveTier: Int,
    ): ByteArray {
        assertLength(transcriptHash32, 32, "transcriptHash")
        assertLength(sessionId32, 32, "sessionId")
        return ByteArrayOutputStream().apply {
            write(domainHandshakeS2C)
            write(transcriptHash32)
            write(sessionId32)
            writeUint64BE(expiresUnixSecs)
            write(effectiveTier and 0xFF)
        }.toByteArray()
    }

    @Throws(KirikaCryptoException::class)
    fun deriveSessionHmacKey(
        sharedSecret32: ByteArray,
        serverNonce32: ByteArray,
        clientNonce16: ByteArray,
        transcriptHash32: ByteArray,
        sessionId32: ByteArray,
    ): ByteArray {
        assertLength(sharedSecret32, 32, "sharedSecret")
        assertLength(serverNonce32, 32, "serverNonce")
        assertLength(clientNonce16, 16, "clientNonce")
        assertLength(transcriptHash32, 32, "transcriptHash")
        assertLength(sessionId32, 32, "sessionId")

        val salt = ByteArrayOutputStream(48).apply {
            write(serverNonce32)
            write(clientNonce16)
        }.toByteArray()

        val info = ByteArrayOutputStream(domainReqHmacInfo.size + 64).apply {
            write(domainReqHmacInfo)
            write(transcriptHash32)
            write(sessionId32)
        }.toByteArray()

        return hkdfSha256(ikm = sharedSecret32, salt = salt, info = info, outputByteCount = 32)
    }

    // MARK: - Kirika-HMAC-v1 Request Signing

    fun buildCanonicalRequest(
        sidHexLower: String,
        httpMethodUpper: String,
        canonicalRoutedPath: String,
        rawQueryBytes: ByteArray = ByteArray(0),
        canonicalContentType: String = "application/json",
        connectProtocolVersion: String = "1",
        effectiveTimeoutHeader: String = "",
        tsAsciiDecimal: String,
        nonceHexLower: String,
        rawBodyBytes: ByteArray,
    ): ByteArray {
        val queryHashHex = hexEncode(sha256(rawQueryBytes))
        val bodyHashHex = hexEncode(sha256(rawBodyBytes))
        val canonical = listOf(
            "kirika-req-v1",
            sidHexLower,
            httpMethodUpper,
            canonicalRoutedPath,
            queryHashHex,
            canonicalContentType,
            connectProtocolVersion,
            effectiveTimeoutHeader,
            tsAsciiDecimal,
            nonceHexLower,
            bodyHashHex,
        ).joinToString("\n")
        return canonical.toByteArray(Charsets.UTF_8)
    }

    @Throws(KirikaCryptoException::class)
    fun formatAuthorizationHeader(
        sessionHmacKey32: ByteArray,
        sidHexLower: String,
        httpMethodUpper: String,
        canonicalRoutedPath: String,
        rawQueryBytes: ByteArray = ByteArray(0),
        canonicalContentType: String = "application/json",
        connectProtocolVersion: String = "1",
        effectiveTimeoutHeader: String = "",
        tsAsciiDecimal: String,
        nonceHexLower: String,
        rawBodyBytes: ByteArray,
    ): String {
        assertLength(sessionHmacKey32, 32, "sessionHmacKey")
        val canonical = buildCanonicalRequest(
            sidHexLower = sidHexLower,
            httpMethodUpper = httpMethodUpper,
            canonicalRoutedPath = canonicalRoutedPath,
            rawQueryBytes = rawQueryBytes,
            canonicalContentType = canonicalContentType,
            connectProtocolVersion = connectProtocolVersion,
            effectiveTimeoutHeader = effectiveTimeoutHeader,
            tsAsciiDecimal = tsAsciiDecimal,
            nonceHexLower = nonceHexLower,
            rawBodyBytes = rawBodyBytes,
        )
        val mac = hmacSha256(key = sessionHmacKey32, message = canonical)
        return "${AUTH_SCHEME_PREFIX}sid=$sidHexLower, ts=$tsAsciiDecimal, nonce=$nonceHexLower, mac=${hexEncode(mac)}"
    }

    /**
     * Formats `Authorization: Kirika-HMAC-v1 ...` for signed HTTP `GET` endpoints
     * (`/api/v1/companion/events` and `/health`): signs method `GET`, exact [canonicalRoutedPath],
     * empty query, empty `Content-Type`, `Connect-Protocol-Version: 1`, empty timeout, and empty body.
     */
    @Throws(KirikaCryptoException::class)
    fun formatSignedGetAuthorizationHeader(
        sessionHmacKey32: ByteArray,
        sidHexLower: String,
        canonicalRoutedPath: String,
        tsAsciiDecimal: String,
        nonceHexLower: String,
    ): String = formatAuthorizationHeader(
        sessionHmacKey32 = sessionHmacKey32,
        sidHexLower = sidHexLower,
        httpMethodUpper = "GET",
        canonicalRoutedPath = canonicalRoutedPath,
        rawQueryBytes = ByteArray(0),
        canonicalContentType = "",
        connectProtocolVersion = "1",
        effectiveTimeoutHeader = "",
        tsAsciiDecimal = tsAsciiDecimal,
        nonceHexLower = nonceHexLower,
        rawBodyBytes = ByteArray(0),
    )

    // MARK: - P-256 ECDSA / ECDH Helpers

    fun generateP256KeyPair(): P256KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val kp = gen.generateKeyPair()
        val priv = kp.private as ECPrivateKey
        val pub = kp.public as ECPublicKey
        return P256KeyPair(
            privateKeyRaw32 = toFixedUnsigned32(priv.s),
            publicKeyX963_65 = encodePublicKeyX963(pub),
        )
    }

    @Throws(KirikaCryptoException::class)
    fun signP256Fixed64(privateKeyRaw32: ByteArray, message: ByteArray): ByteArray {
        assertLength(privateKeyRaw32, 32, "privateKeyRaw")
        val privKey = decodePrivateKeyRaw32(privateKeyRaw32)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privKey, secureRandom)
        signer.update(message)
        val derSig = signer.sign()
        return derToP1363(derSig)
    }

    @Throws(KirikaCryptoException::class)
    fun verifyP256Fixed64(
        publicKeyX963_65: ByteArray,
        message: ByteArray,
        signature64: ByteArray,
    ): Boolean {
        if (publicKeyX963_65.size != 65 || signature64.size != 64) return false
        val pubKey = decodePublicKeyX963(publicKeyX963_65)
        val derSig = p1363ToDer(signature64)
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(pubKey)
        verifier.update(message)
        return verifier.verify(derSig)
    }

    @Throws(KirikaCryptoException::class)
    fun ecdhAgreeP256(privateKeyRaw32: ByteArray, peerPublicKeyX963_65: ByteArray): ByteArray {
        assertLength(privateKeyRaw32, 32, "privateKeyRaw")
        if (peerPublicKeyX963_65.size != 65 || peerPublicKeyX963_65[0] != 0x04.toByte()) {
            throw KirikaCryptoException.InvalidPublicKey()
        }
        val privKey = decodePrivateKeyRaw32(privateKeyRaw32)
        val peerPub = decodePublicKeyX963(peerPublicKeyX963_65)
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privKey)
        ka.doPhase(peerPub, true)
        val rawSecret = ka.generateSecret()
        return normalizeFixed32(rawSecret)
    }

    internal fun encodePublicKeyX963(pub: ECPublicKey): ByteArray {
        val x = toFixedUnsigned32(pub.w.affineX)
        val y = toFixedUnsigned32(pub.w.affineY)
        return ByteArray(65).apply {
            this[0] = 0x04
            System.arraycopy(x, 0, this, 1, 32)
            System.arraycopy(y, 0, this, 33, 32)
        }
    }

    internal fun decodePublicKeyX963(bytes: ByteArray): ECPublicKey {
        if (bytes.size != 65 || bytes[0] != 0x04.toByte()) {
            throw KirikaCryptoException.InvalidPublicKey()
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), p256Params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    internal fun decodePrivateKeyRaw32(raw32: ByteArray): ECPrivateKey {
        val s = BigInteger(1, raw32)
        val spec = ECPrivateKeySpec(s, p256Params)
        return KeyFactory.getInstance("EC").generatePrivate(spec) as ECPrivateKey
    }

    internal fun derToP1363(der: ByteArray, componentSize: Int = 32): ByteArray {
        if (der.size < 8 || der[0] != 0x30.toByte()) {
            throw KirikaCryptoException.InvalidEncoding("Invalid DER ECDSA signature sequence header.")
        }
        var offset = 1
        val seqLenByte = der[offset++].toInt() and 0xFF
        if ((seqLenByte and 0x80) != 0) {
            val lenCount = seqLenByte and 0x7F
            if (lenCount == 0 || offset + lenCount > der.size) {
                throw KirikaCryptoException.InvalidEncoding("Invalid DER ECDSA length.")
            }
            offset += lenCount
        }
        if (offset >= der.size || der[offset++] != 0x02.toByte()) {
            throw KirikaCryptoException.InvalidEncoding("Invalid DER ECDSA r integer tag.")
        }
        val rLen = der[offset++].toInt() and 0xFF
        if (offset + rLen > der.size) {
            throw KirikaCryptoException.InvalidEncoding("Truncated DER ECDSA r integer.")
        }
        val rBytes = der.copyOfRange(offset, offset + rLen)
        offset += rLen

        if (offset >= der.size || der[offset++] != 0x02.toByte()) {
            throw KirikaCryptoException.InvalidEncoding("Invalid DER ECDSA s integer tag.")
        }
        val sLen = der[offset++].toInt() and 0xFF
        if (offset + sLen > der.size) {
            throw KirikaCryptoException.InvalidEncoding("Truncated DER ECDSA s integer.")
        }
        val sBytes = der.copyOfRange(offset, offset + sLen)

        val out = ByteArray(componentSize * 2)
        copyUnsignedComponent(rBytes, out, 0, componentSize)
        copyUnsignedComponent(sBytes, out, componentSize, componentSize)
        return out
    }

    internal fun p1363ToDer(sig64: ByteArray): ByteArray {
        assertLength(sig64, 64, "signature64")
        val r = encodeDerInteger(sig64.copyOfRange(0, 32))
        val s = encodeDerInteger(sig64.copyOfRange(32, 64))
        val totalLen = r.size + s.size
        return ByteArrayOutputStream(totalLen + 3).apply {
            write(0x30)
            if (totalLen >= 128) {
                write(0x81)
            }
            write(totalLen)
            write(r)
            write(s)
        }.toByteArray()
    }

    private fun encodeDerInteger(unsignedBytes: ByteArray): ByteArray {
        var start = 0
        while (start < unsignedBytes.size - 1 && unsignedBytes[start] == 0.toByte()) {
            start++
        }
        val needsLeadingZero = (unsignedBytes[start].toInt() and 0x80) != 0
        val payloadLen = (unsignedBytes.size - start) + if (needsLeadingZero) 1 else 0
        return ByteArrayOutputStream(payloadLen + 2).apply {
            write(0x02)
            write(payloadLen)
            if (needsLeadingZero) write(0x00)
            write(unsignedBytes, start, unsignedBytes.size - start)
        }.toByteArray()
    }

    private fun copyUnsignedComponent(src: ByteArray, dst: ByteArray, dstOffset: Int, size: Int) {
        var srcStart = 0
        while (srcStart < src.size - 1 && src[srcStart] == 0.toByte()) {
            srcStart++
        }
        val len = src.size - srcStart
        if (len > size) {
            throw KirikaCryptoException.InvalidEncoding("ECDSA component exceeds $size bytes.")
        }
        System.arraycopy(src, srcStart, dst, dstOffset + (size - len), len)
    }

    private fun toFixedUnsigned32(value: BigInteger): ByteArray =
        normalizeFixed32(value.toByteArray())

    private fun normalizeFixed32(raw: ByteArray): ByteArray {
        var start = 0
        while (start < raw.size - 1 && raw[start] == 0.toByte() && (raw.size - start) > 32) {
            start++
        }
        val len = raw.size - start
        if (len > 32) {
            throw KirikaCryptoException.InvalidEncoding("Scalar exceeds 32 bytes.")
        }
        val out = ByteArray(32)
        System.arraycopy(raw, start, out, 32 - len, len)
        return out
    }

    // MARK: - Hex & Base64 / Base64URL

    private val hexChars = "0123456789abcdef".toCharArray()

    fun hexEncode(data: ByteArray): String {
        val chars = CharArray(data.size * 2)
        for (i in data.indices) {
            val v = data[i].toInt() and 0xFF
            chars[i * 2] = hexChars[v ushr 4]
            chars[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(chars)
    }

    fun hexDecode(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun base64Encode(data: ByteArray): String =
        Base64.getEncoder().encodeToString(data)

    fun base64Decode(input: String): ByteArray? =
        try {
            Base64.getDecoder().decode(input.trim())
        } catch (_: IllegalArgumentException) {
            null
        }

    fun base64UrlDecode(input: String): ByteArray? {
        var normalized = input.trim().replace('-', '+').replace('_', '/')
        val rem = normalized.length % 4
        if (rem != 0) {
            normalized += "=".repeat(4 - rem)
        }
        return base64Decode(normalized)
    }

    private fun ByteArrayOutputStream.writeUint16BE(value: Int) {
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }

    private fun ByteArrayOutputStream.writeUint64BE(value: Long) {
        for (shift in 56 downTo 0 step 8) {
            write(((value ushr shift) and 0xFFL).toInt())
        }
    }

    private fun assertLength(data: ByteArray, expected: Int, field: String) {
        if (data.size != expected) {
            throw KirikaCryptoException.InvalidByteLength(field, expected, data.size)
        }
    }
}
