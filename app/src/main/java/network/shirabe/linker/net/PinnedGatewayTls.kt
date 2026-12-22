package network.shirabe.linker.net

import android.annotation.SuppressLint
import network.shirabe.linker.core.KirikaCrypto
import network.shirabe.linker.core.normalizeGatewayPin
import okhttp3.OkHttpClient
import okhttp3.internal.tls.OkHostnameVerifier
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertPathValidator
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Checks a gateway's TLS certificate against the SHA-256 pin from its pairing QR code.
 *
 * Kirika Core pins its gateway CA, not the server certificate, so that the server certificate can
 * be renewed without pairing again. The server sends both.
 *
 * The pin may name the server certificate itself or the CA that issued it. Finding the pinned CA in
 * the chain proves nothing, because anyone can download and send it. The server certificate must
 * really be issued by it and be valid now. It must also be made out for the host, which only the
 * hostname verifier of [buildHttpClient] can check. Use the trust manager together with it.
 *
 * With a pin, system trust does not count. Without one, normal system trust applies.
 */
@SuppressLint("CustomX509TrustManager")
class PinnedGatewayTrustManager(
    pinnedCertFingerprintHex: String?,
    private val systemTrustManager: X509TrustManager = defaultSystemTrustManager(),
) : X509TrustManager {
    /** A pin that is present but unusable refuses every certificate. All zeros means no pin. */
    private val isPinned: Boolean = pinnedCertFingerprintHex.orEmpty().any { it != '0' }
    private val pinnedFpBytes: ByteArray? = pinnedCertFingerprintHex
        ?.let(::normalizeGatewayPin)
        ?.let { KirikaCrypto.hexDecode(it) }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        systemTrustManager.checkClientTrusted(chain, authType)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Empty server certificate chain.")
        }
        if (!isPinned) return systemTrustManager.checkServerTrusted(chain, authType)
        when (val index = chain.indexOfFirst(::matchesPin)) {
            -1 -> throw CertificateException("Gateway TLS certificate did not match the paired SHA-256 pin.")
            0 -> Unit
            else -> checkIssuedBy(chain[index], chain.take(index))
        }
    }

    private fun matchesPin(certificate: X509Certificate): Boolean =
        pinnedFpBytes != null &&
            KirikaCrypto.constantTimeEqual(KirikaCrypto.sha256(certificate.encoded), pinnedFpBytes)

    /** Validates [path], server certificate first, with the pinned [ca] as the only trust anchor. */
    private fun checkIssuedBy(ca: X509Certificate, path: List<X509Certificate>) {
        // Path validation takes the anchor as given and does not look at its own fields.
        ca.checkValidity()
        if (ca.basicConstraints < 0 || ca.keyUsage?.getOrNull(KEY_USAGE_CERT_SIGN) == false) {
            throw CertificateException("The pinned gateway certificate is not a CA.")
        }
        val usages = path.first().extendedKeyUsage
        if (usages != null && EKU_SERVER_AUTH !in usages && EKU_ANY !in usages) {
            throw CertificateException("Gateway TLS certificate is not valid for a server.")
        }
        try {
            CertPathValidator.getInstance("PKIX").validate(
                CertificateFactory.getInstance("X.509").generateCertPath(path),
                // The gateway CA publishes no revocation data, and a LAN client may be offline.
                PKIXParameters(setOf(TrustAnchor(ca, null))).apply { isRevocationEnabled = false },
            )
        } catch (e: GeneralSecurityException) {
            throw CertificateException("Gateway TLS certificate was not issued by the paired gateway CA.", e)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> =
        systemTrustManager.acceptedIssuers

    /** Whether the pin names the server certificate itself. A pinned CA never counts here. */
    fun isServerCertificatePinned(session: SSLSession): Boolean {
        val certs = try {
            session.peerCertificates
        } catch (_: Exception) {
            return false
        }
        val leaf = certs.firstOrNull() as? X509Certificate ?: return false
        return matchesPin(leaf)
    }

    companion object {
        /** `keyCertSign` in [X509Certificate.getKeyUsage]. */
        private const val KEY_USAGE_CERT_SIGN = 5
        private const val EKU_SERVER_AUTH = "1.3.6.1.5.5.7.3.1"
        private const val EKU_ANY = "2.5.29.37.0"

        fun defaultSystemTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers
                .filterIsInstance<X509TrustManager>()
                .firstOrNull()
                ?: throw IllegalStateException("No default X509TrustManager available.")
        }

        fun buildHttpClient(
            pinnedCertFingerprintHex: String?,
            timeoutSeconds: Long = 10L,
            readTimeoutSeconds: Long = timeoutSeconds,
        ): OkHttpClient {
            val trustManager = PinnedGatewayTrustManager(pinnedCertFingerprintHex)
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
            }
            // Exactly one server has a pinned server certificate, whatever its names say. A pinned CA
            // can issue for many hosts, so its certificates must name this one.
            val hostnameVerifier = HostnameVerifier { hostname, session ->
                OkHostnameVerifier.verify(hostname, session) ||
                    trustManager.isServerCertificatePinned(session)
            }
            return OkHttpClient.Builder()
                .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .hostnameVerifier(hostnameVerifier)
                .build()
        }
    }
}
