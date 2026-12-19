package network.shirabe.linker.net

import android.annotation.SuppressLint
import network.shirabe.linker.core.KirikaCrypto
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
 * Certificate-pinned TLS trust manager matching iOS `PinnedGatewayTLSDelegate` 1:1.
 *
 * Accepts a server certificate chain if and only if:
 * 1. The Android system trust store (including user-installed Gateway CA `.crt`) trusts it, OR
 * 2. A certificate in the presented chain matches the exact 64-hex SHA-256 DER fingerprint
 *    pinned from the user's Shirabe pairing QR code (compared in constant time).
 */
@SuppressLint("CustomX509TrustManager")
class PinnedGatewayTrustManager(
    pinnedCertFingerprintHex: String?,
    private val systemTrustManager: X509TrustManager = defaultSystemTrustManager(),
) : X509TrustManager {
    private val pinnedFpBytes: ByteArray? = pinnedCertFingerprintHex
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.length == 64 }
        ?.let { KirikaCrypto.hexDecode(it) }
        ?.takeIf { it.size == 32 && it.any { b -> b != 0.toByte() } }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        systemTrustManager.checkClientTrusted(chain, authType)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Empty server certificate chain.")
        }
        try {
            systemTrustManager.checkServerTrusted(chain, authType)
            return
        } catch (systemError: CertificateException) {
            val expected = pinnedFpBytes ?: throw systemError
            for (cert in chain) {
                val actual = KirikaCrypto.sha256(cert.encoded)
                if (KirikaCrypto.constantTimeEqual(actual, expected)) {
                    return
                }
            }
            throw CertificateException(
                "Server certificate not trusted by system CA and did not match pinned SHA-256 fingerprint.",
                systemError,
            )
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
        for (cert in certs) {
            if (cert is X509Certificate) {
                val actual = KirikaCrypto.sha256(cert.encoded)
                if (KirikaCrypto.constantTimeEqual(actual, expected)) {
                    return true
                }
            }
        }
        return false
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
