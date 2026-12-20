package network.shirabe.linker.net

import android.annotation.SuppressLint
import network.shirabe.linker.core.KirikaCrypto
import network.shirabe.linker.core.normalizeGatewayPin
import okhttp3.OkHttpClient
import okhttp3.internal.tls.OkHostnameVerifier
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Certificate-pinned TLS trust manager for the paired gateway.
 *
 * With a paired pin, require an exact DER match even for publicly trusted certificates.
 * Only unpinned endpoints use normal system trust and hostname verification.
 */
@SuppressLint("CustomX509TrustManager")
class PinnedGatewayTrustManager(
    pinnedCertFingerprintHex: String?,
    private val systemTrustManager: X509TrustManager = defaultSystemTrustManager(),
) : X509TrustManager {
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
        val expected = pinnedFpBytes ?: return systemTrustManager.checkServerTrusted(chain, authType)
        if (!KirikaCrypto.constantTimeEqual(KirikaCrypto.sha256(chain.first().encoded), expected)) {
            throw CertificateException("Gateway TLS certificate did not match the paired SHA-256 pin.")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> =
        systemTrustManager.acceptedIssuers

    fun matchesPinnedCertificate(session: SSLSession): Boolean {
        val expected = pinnedFpBytes ?: return false
        val certs = try {
            session.peerCertificates
        } catch (_: Exception) {
            return false
        }
        val leaf = certs.firstOrNull() as? X509Certificate ?: return false
        return KirikaCrypto.constantTimeEqual(KirikaCrypto.sha256(leaf.encoded), expected)
    }

    companion object {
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
            val hostnameVerifier = HostnameVerifier { hostname, session ->
                OkHostnameVerifier.verify(hostname, session) ||
                    trustManager.matchesPinnedCertificate(session)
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
