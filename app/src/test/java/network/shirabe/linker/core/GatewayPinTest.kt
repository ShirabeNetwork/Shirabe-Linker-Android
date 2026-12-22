package network.shirabe.linker.core

import network.shirabe.linker.net.PinnedGatewayTrustManager
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.X509TrustManager

/**
 * The fixtures are throwaway P-256 certificates, valid until 2125. `ca` and `leaf` have the profile of
 * Kirika's gateway, with critical name constraints on the CA. `leaf` is made out for 192.168.1.10,
 * 127.0.0.1 and mac.local. `impostor` copies every name and key id, but another key issued it. The
 * imported chain stands for a certificate that the user brought along.
 */
class GatewayPinTest {
    @Test
    fun fullPinWinsEvenIfPlatformAcceptsAnotherCertificateOrPrefixMatches() {
        val certs = PinnedGatewayTrustManager.defaultSystemTrustManager().acceptedIssuers
        val hex = pin(certs.first())
        val spaced = hex.uppercase().chunked(2).joinToString(": ")
        val manager = PinnedGatewayTrustManager(spaced, acceptsEverything)
        manager.checkServerTrusted(arrayOf(certs.first()), "RSA")
        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(arrayOf(certs.last(), certs.first()), "RSA")
        }
        assertRefused(flipLastBit(hex), certs.first())
    }

    @Test
    fun acceptsTheServerCertificateIssuedByThePinnedCa() {
        // The QR code carries the CA pin. Comparing it with the server certificate only is what made
        // the app pause the relay and send all traffic past the Mac.
        assertNotEquals(pin(ca), pin(leaf))
        for (host in listOf("192.168.1.10", "mac.local")) {
            assertTrue(accepts(pin(ca), host, leaf, ca))
            assertTrue(accepts(pin(ca).uppercase().chunked(2).joinToString(":"), host, leaf, ca))
            assertTrue(accepts(pin(importedRoot), host, imported, intermediate, importedRoot))
            assertTrue(accepts(pin(intermediate), host, imported, intermediate))
        }
    }

    @Test
    fun refusesAnotherHostBehindAPinnedCa() {
        for (host in listOf("192.168.1.11", "other.local", "local")) {
            assertFalse(accepts(pin(ca), host, leaf, ca))
        }
    }

    @Test
    fun refusesACopiedCaBehindAnotherKey() {
        assertRefused(pin(ca), impostor, ca)
        assertRefused(pin(ca), impostor, leaf, ca)
        assertRefused(pin(importedRoot), impostor, intermediate, importedRoot)
        assertRefused(pin(leaf), impostor, leaf)
        assertRefused(pin(importedRoot), imported, importedRoot)
    }

    @Test
    fun refusesAnExpiredCertificateAndOneThatIsNotForServers() {
        assertRefused(pin(ca), expired, ca)
        assertRefused(pin(ca), clientOnly, ca)
    }

    @Test
    fun refusesWithoutAUsablePin() {
        assertRefused(flipLastBit(pin(ca)), leaf, ca)
        assertRefused(pin(ca).take(16), leaf, ca)
        assertRefused("not a pin", leaf, ca)
        assertRefused(pin(ca), leaf)
        // Without any pin, system trust decides.
        for (none in listOf(null, "", "0".repeat(64))) {
            PinnedGatewayTrustManager(none, acceptsEverything).checkServerTrusted(arrayOf(leaf, ca), "ECDSA")
            assertThrows(CertificateException::class.java) {
                PinnedGatewayTrustManager(none).checkServerTrusted(arrayOf(leaf, ca), "ECDSA")
            }
        }
    }

    @Test
    fun acceptsAPinnedServerCertificate() {
        assertTrue(accepts(pin(leaf), "192.168.1.10", leaf))
        assertTrue(accepts(pin(leaf), "192.168.1.10", leaf, ca))
        // Same as on iOS: this pin names one single server, so the address does not matter.
        assertTrue(accepts(pin(leaf), "192.168.1.11", leaf))
    }

    @Test
    fun checksIssuerAndHostInARealHandshake() {
        serve(leafKey, leaf, ca) { port ->
            assertEquals(200, get(pin(ca), "127.0.0.1", port))
            assertThrows(SSLPeerUnverifiedException::class.java) { get(pin(ca), "localhost", port) }
            assertThrows(SSLHandshakeException::class.java) { get(flipLastBit(pin(ca)), "127.0.0.1", port) }
            assertThrows(SSLHandshakeException::class.java) { get(null, "127.0.0.1", port) }
        }
        serve(impostorKey, impostor, ca) { port ->
            assertThrows(SSLHandshakeException::class.java) { get(pin(ca), "127.0.0.1", port) }
        }
    }

    private fun assertRefused(pin: String, vararg chain: X509Certificate) {
        assertThrows(CertificateException::class.java) {
            PinnedGatewayTrustManager(pin, acceptsEverything).checkServerTrusted(chain, "ECDSA")
        }
    }

    /** Both checks that OkHttp makes for a connection to [host]. */
    private fun accepts(pin: String, host: String, vararg chain: X509Certificate): Boolean {
        PinnedGatewayTrustManager(pin).checkServerTrusted(chain, "ECDSA")
        val session = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SSLSession::class.java)) { _, method, _ ->
            check(method.name == "getPeerCertificates") { method.name }
            chain
        } as SSLSession
        return PinnedGatewayTrustManager.buildHttpClient(pin).hostnameVerifier.verify(host, session)
    }

    private fun get(pin: String?, host: String, port: Int): Int =
        PinnedGatewayTrustManager.buildHttpClient(pin)
            .newCall(Request.Builder().url("https://$host:$port/").build())
            .execute().use { it.code }

    private fun serve(key: PrivateKey, vararg chain: X509Certificate, block: (port: Int) -> Unit) {
        val store = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("gateway", key, CharArray(0), chain)
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(store, CharArray(0)) }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        MockWebServer().use { server ->
            server.useHttps(tls.socketFactory, false)
            server.enqueue(MockResponse())
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            block(server.port)
        }
    }

    private companion object {
        val acceptsEverything = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }

        fun pin(certificate: X509Certificate): String =
            KirikaCrypto.hexEncode(KirikaCrypto.sha256(certificate.encoded))

        fun flipLastBit(pin: String): String = pin.dropLast(1) + (pin.last().digitToInt(16) xor 1).toString(16)

        fun certificate(base64: String): X509Certificate = CertificateFactory.getInstance("X.509")
            .generateCertificate(Base64.getMimeDecoder().decode(base64).inputStream()) as X509Certificate

        fun privateKey(base64: String): PrivateKey = KeyFactory.getInstance("EC")
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(base64)))

        val ca = certificate(
            """
            MIIB5zCCAY2gAwIBAgIBATAKBggqhkjOPQQDAjAsMRgwFgYDVQQDDA9UZXN0IEdhdGV3YXkgQ0ExEDAOBgNVBAoMB1NoaXJhYmUw
            IBcNMjUwMTAxMDAwMDAwWhgPMjEyNTAxMDEwMDAwMDBaMCwxGDAWBgNVBAMMD1Rlc3QgR2F0ZXdheSBDQTEQMA4GA1UECgwHU2hp
            cmFiZTBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABJE63Q0CCLYEawxlbYXuSryTbj7pkxKAR4lniOv6VhdwZ3LRxxJAbqK6YJ4z
            Km69LIDnKOtCCTE89rlIWnAjRQejgZ0wgZowEgYDVR0TAQH/BAgwBgEB/wIBADAOBgNVHQ8BAf8EBAMCAQYwHQYDVR0OBBYEFC7B
            64OjqaPsXixaQQnJN++AUgk/MFUGA1UdHgEB/wRLMEmgRzAKhwh/AAAA/wAAADAKhwgKAAAA/wAAADAKhwisEAAA//AAADAKhwjA
            qAAA//8AADALgglsb2NhbGhvc3QwCIIGLmxvY2FsMAoGCCqGSM49BAMCA0gAMEUCIQCemC2agkp8jJsGWJNpsDKJPj34vebJDqc9
            FcOxP85OfwIgVRm5OZgHCQqGovPkUlhB8A3MWUB/7NKPNp0n0ny3lXo=
            """,
        )
        val leaf = certificate(
            """
            MIIBzTCCAXOgAwIBAgIBAjAKBggqhkjOPQQDAjAsMRgwFgYDVQQDDA9UZXN0IEdhdGV3YXkgQ0ExEDAOBgNVBAoMB1NoaXJhYmUw
            IBcNMjUwMTAxMDAwMDAwWhgPMjEyNTAxMDEwMDAwMDBaMBcxFTATBgNVBAMMDFRlc3QgR2F0ZXdheTBZMBMGByqGSM49AgEGCCqG
            SM49AwEHA0IABHCqBwCTKIxy7rAJX3Y7FXok4+/XM8foVIfGJiIQALR7Hfybi/TZ8i7EytdKLue5H667/qdUXTDI13+x7HgVUlaj
            gZgwgZUwDAYDVR0TAQH/BAIwADAOBgNVHQ8BAf8EBAMCB4AwEwYDVR0lBAwwCgYIKwYBBQUHAwEwIAYDVR0RBBkwF4cEwKgBCocE
            fwAAAYIJbWFjLmxvY2FsMB0GA1UdDgQWBBSsqZMgOeBnIf3Rr1Gxc2VWa/K1fDAfBgNVHSMEGDAWgBQuweuDo6mj7F4sWkEJyTfv
            gFIJPzAKBggqhkjOPQQDAgNIADBFAiAI0KMLt0wJvHaZVIJtL2+mCwJIWD6jp3mPuDiJmSCEGAIhAK7Sbk4DylHfrVv31VqN0iaa
            e4On62GZnAIy5yLvahgM
            """,
        )
        val impostor = certificate(
            """
            MIIBzTCCAXOgAwIBAgIBAjAKBggqhkjOPQQDAjAsMRgwFgYDVQQDDA9UZXN0IEdhdGV3YXkgQ0ExEDAOBgNVBAoMB1NoaXJhYmUw
            IBcNMjUwMTAxMDAwMDAwWhgPMjEyNTAxMDEwMDAwMDBaMBcxFTATBgNVBAMMDFRlc3QgR2F0ZXdheTBZMBMGByqGSM49AgEGCCqG
            SM49AwEHA0IABMaxcCIl2nu3WeHA+81Z67YmoeMDbmpLiSdyYHWkXo+Vju7L/tRaa7dnJ1ZKUyMWfdkCMNPXcyPfJ8k1NLL84uKj
            gZgwgZUwDAYDVR0TAQH/BAIwADAOBgNVHQ8BAf8EBAMCB4AwEwYDVR0lBAwwCgYIKwYBBQUHAwEwIAYDVR0RBBkwF4cEwKgBCocE
            fwAAAYIJbWFjLmxvY2FsMB0GA1UdDgQWBBRGHSjHOZDAmZXakTDttnhnRBhbuzAfBgNVHSMEGDAWgBQuweuDo6mj7F4sWkEJyTfv
            gFIJPzAKBggqhkjOPQQDAgNIADBFAiEAkX7yjCae0RCXKy/6HR6/cO02EfZSXSophPOpYlQdb6ACIBnf2bowNyEifywweQD0ci3J
            nwZJSH32J65noMZtFS12
            """,
        )
        val expired = certificate(
            """
            MIIByzCCAXGgAwIBAgIBAzAKBggqhkjOPQQDAjAsMRgwFgYDVQQDDA9UZXN0IEdhdGV3YXkgQ0ExEDAOBgNVBAoMB1NoaXJhYmUw
            HhcNMjUwMTAxMDAwMDAwWhcNMjYwMTAxMDAwMDAwWjAXMRUwEwYDVQQDDAxUZXN0IEdhdGV3YXkwWTATBgcqhkjOPQIBBggqhkjO
            PQMBBwNCAAQwP5Apkj6wAQTMtXt5u7fwhPyD/4Zh/mluDgaxgl13NfrxjHKnvxvBvFXYs4+EIk0JkSFHG0jUPRxT6aHYwSNCo4GY
            MIGVMAwGA1UdEwEB/wQCMAAwDgYDVR0PAQH/BAQDAgeAMBMGA1UdJQQMMAoGCCsGAQUFBwMBMCAGA1UdEQQZMBeHBMCoAQqHBH8A
            AAGCCW1hYy5sb2NhbDAdBgNVHQ4EFgQUIdBhU1Uq+jEh6b9GNcAvwklTByMwHwYDVR0jBBgwFoAULsHrg6Opo+xeLFpBCck374BS
            CT8wCgYIKoZIzj0EAwIDSAAwRQIhAJKtmBbTpu1FOFqfcvQJYGAn+KF8ww/8pnPnz8UjwJsqAiBvSlvGAdQTa8nQYPh/cAUqyLrg
            AXQQ9etqraO3xcQsAQ==
            """,
        )
        val clientOnly = certificate(
            """
            MIIByzCCAXOgAwIBAgIBBTAKBggqhkjOPQQDAjAsMRgwFgYDVQQDDA9UZXN0IEdhdGV3YXkgQ0ExEDAOBgNVBAoMB1NoaXJhYmUw
            IBcNMjUwMTAxMDAwMDAwWhgPMjEyNTAxMDEwMDAwMDBaMBcxFTATBgNVBAMMDFRlc3QgR2F0ZXdheTBZMBMGByqGSM49AgEGCCqG
            SM49AwEHA0IABA2Vtg6oYMkGXYO5ADvJtLW8BmAifpMIjS7XMjwm6BkOKG4DaBRbLmPmbQtOPXNTnpP4nTsmxibV41YbTW/f7yyj
            gZgwgZUwDAYDVR0TAQH/BAIwADAOBgNVHQ8BAf8EBAMCB4AwEwYDVR0lBAwwCgYIKwYBBQUHAwIwIAYDVR0RBBkwF4cEwKgBCocE
            fwAAAYIJbWFjLmxvY2FsMB0GA1UdDgQWBBS9HgianSXTfqPeFeTakHPR6+fYYTAfBgNVHSMEGDAWgBQuweuDo6mj7F4sWkEJyTfv
            gFIJPzAKBggqhkjOPQQDAgNGADBDAiBOfnEX84kkC+PT6lZ+sAXVZs6JeBCj7eZXWWLLPU2wKAIfKmkad0CjIc0EDMDLsiBIiBAc
            9lrBGS4MJcxrlqw3Dg==
            """,
        )
        val importedRoot = certificate(
            """
            MIIBbDCCAROgAwIBAgIBATAKBggqhkjOPQQDAjAdMRswGQYDVQQDDBJUZXN0IEltcG9ydGVkIFJvb3QwIBcNMjUwMTAxMDAwMDAw
            WhgPMjEyNTAxMDEwMDAwMDBaMB0xGzAZBgNVBAMMElRlc3QgSW1wb3J0ZWQgUm9vdDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IA
            BIj3v9fg2GmMdxPsDJclxwD/f9eTaRfZIctBTNzSTpVgYk+0kri3solmAoqKvzpUFVb9ThkD7Kd7any6EYmwxg6jQjBAMA8GA1Ud
            EwEB/wQFMAMBAf8wDgYDVR0PAQH/BAQDAgEGMB0GA1UdDgQWBBQ7TdTAIO3RxyshTg2kw/MBdHjhFjAKBggqhkjOPQQDAgNHADBE
            AiBm+wYyrSWf/DjczjYTrQGbZ9oe23ziEEFUM6FNkQEfoAIgfDUgt0+BIH/Y/4tfEGmBXyEWUlmEEKVxIiP9odpGJT8=
            """,
        )
        val intermediate = certificate(
            """
            MIIBljCCATygAwIBAgIBBDAKBggqhkjOPQQDAjAdMRswGQYDVQQDDBJUZXN0IEltcG9ydGVkIFJvb3QwIBcNMjUwMTAxMDAwMDAw
            WhgPMjEyNTAxMDEwMDAwMDBaMCUxIzAhBgNVBAMMGlRlc3QgSW1wb3J0ZWQgSW50ZXJtZWRpYXRlMFkwEwYHKoZIzj0CAQYIKoZI
            zj0DAQcDQgAEIb/mzWpk5fsOjTOeZUFnrRegsgIs39r+AZmsDktQnQn5xksw1F+CYHR3MbCoO7ib9AhCeu7TEdvMwEEscLX7zaNj
            MGEwDwYDVR0TAQH/BAUwAwEB/zAOBgNVHQ8BAf8EBAMCAQYwHQYDVR0OBBYEFKaP3QUjv3WJEMNo6KGCyXW1JewnMB8GA1UdIwQY
            MBaAFDtN1MAg7dHHKyFODaTD8wF0eOEWMAoGCCqGSM49BAMCA0gAMEUCIQDEm2w5D8SNwuuCAS8L1N8V2ETV6kfUJnoQCwpji9zm
            FwIgHqGGaWCulCpk51Ta6VkS2Tg/cCA/VJLyFoY5AP2TD+w=
            """,
        )
        val imported = certificate(
            """
            MIIBxjCCAWygAwIBAgIBBjAKBggqhkjOPQQDAjAlMSMwIQYDVQQDDBpUZXN0IEltcG9ydGVkIEludGVybWVkaWF0ZTAgFw0yNTAx
            MDEwMDAwMDBaGA8yMTI1MDEwMTAwMDAwMFowFzEVMBMGA1UEAwwMVGVzdCBHYXRld2F5MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcD
            QgAE8jyF4hAJN/wJ7jbCwAZ2hRUBMUEaOIWHfU6ObXPjS6Oa/r6tIPNLLDHac39yqxXelFTT2WBHnX+8UGPC57InK6OBmDCBlTAM
            BgNVHRMBAf8EAjAAMA4GA1UdDwEB/wQEAwIHgDATBgNVHSUEDDAKBggrBgEFBQcDATAgBgNVHREEGTAXhwTAqAEKhwR/AAABgglt
            YWMubG9jYWwwHQYDVR0OBBYEFDhNcCbYJ+FfNjin6mLuOBuKOLKuMB8GA1UdIwQYMBaAFKaP3QUjv3WJEMNo6KGCyXW1JewnMAoG
            CCqGSM49BAMCA0gAMEUCIQDoSNvaC3qnJJ0xUEnhkZH50sia2d/xcLnTcDwUqOGYFAIgZShXly4NlbYPBxH6JrmWQ60TfNO3DNgy
            TGrK1ZQx7gY=
            """,
        )
        val leafKey = privateKey(
            """
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg6N7m1yHrRTyRShBtUvYvjZAvTEhPGjDlIOyT3nUfdKuhRANCAARw
            qgcAkyiMcu6wCV92OxV6JOPv1zPH6FSHxiYiEAC0ex38m4v02fIuxMrXSi7nuR+uu/6nVF0wyNd/sex4FVJW
            """,
        )
        val impostorKey = privateKey(
            """
            MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgSsRrYKzwNVz1il/OJtJk9NFU9q0A9QTPr3gcHj0O/vyhRANCAATG
            sXAiJdp7t1nhwPvNWeu2JqHjA25qS4kncmB1pF6PlY7uy/7UWmu3ZydWSlMjFn3ZAjDT13Mj3yfJNTSy/OLi
            """,
        )
    }
}
