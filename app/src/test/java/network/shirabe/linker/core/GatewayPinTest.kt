package network.shirabe.linker.core

import network.shirabe.linker.net.PinnedGatewayTrustManager
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

class GatewayPinTest {
    @Test
    fun fullPinWinsEvenIfPlatformAcceptsAnotherCertificateOrPrefixMatches() {
        val certs = PinnedGatewayTrustManager.defaultSystemTrustManager().acceptedIssuers
        val trusted = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers() = certs
        }
        val hex = KirikaCrypto.hexEncode(KirikaCrypto.sha256(certs.first().encoded))
        val spaced = hex.uppercase().chunked(2).joinToString(": ")
        val manager = PinnedGatewayTrustManager(spaced, trusted)
        manager.checkServerTrusted(arrayOf(certs.first()), "RSA")
        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(arrayOf(certs.last(), certs.first()), "RSA")
        }
        val wrong = hex.dropLast(1) + if (hex.last() == '0') "1" else "0"
        assertThrows(CertificateException::class.java) {
            PinnedGatewayTrustManager(wrong, trusted).checkServerTrusted(arrayOf(certs.first()), "RSA")
        }
    }
}
