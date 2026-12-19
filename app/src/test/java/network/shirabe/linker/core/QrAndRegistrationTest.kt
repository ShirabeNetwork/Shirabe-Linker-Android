package network.shirabe.linker.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrAndRegistrationTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parsesLiveShirabeWebUiPairingFragment() {
        val cid = "a".repeat(32)
        val wid = "b".repeat(32)
        val code = "A".repeat(22)
        val fp = "f".repeat(64)
        val raw = "https://192.168.1.50:9443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp"

        val parsed = CompanionQRPayload.parse(raw)
        assertNotNull(parsed)
        assertEquals("192.168.1.50", parsed!!.hostAddress)
        assertEquals(9443, parsed.webUiPort)
        assertTrue(parsed.webUiUsesHttps)
        assertEquals(fp, parsed.gatewayCertFingerprint)
        assertTrue(parsed.sourceKind is CompanionQRPayload.SourceKind.ShirabePairingLink)
        val kind = parsed.sourceKind as CompanionQRPayload.SourceKind.ShirabePairingLink
        assertEquals("remote-t2", kind.scope)
        assertNull(parsed.suggestedSsid)
    }

    @Test
    fun parsesShirabeLinkerPairSchemeIpv4WithAndWithoutSsid() {
        val cid = "a".repeat(32)
        val wid = "b".repeat(32)
        val code = "A".repeat(22)
        val fp = "f".repeat(64)

        val noSsidUrl =
            "shirabe-linker://192.168.1.112:19443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp"
        val parsedNoSsid = CompanionQRPayload.parse(noSsidUrl)
        assertNotNull(parsedNoSsid)
        assertEquals("192.168.1.112", parsedNoSsid!!.hostAddress)
        assertEquals(19443, parsedNoSsid.webUiPort)
        assertTrue(parsedNoSsid.webUiUsesHttps)
        assertEquals(fp, parsedNoSsid.gatewayCertFingerprint)
        assertNull(parsedNoSsid.suggestedSsid)
        val kindNoSsid = parsedNoSsid.sourceKind as CompanionQRPayload.SourceKind.ShirabePairingLink
        assertEquals("remote-t2", kindNoSsid.scope)
        assertEquals(
            "https://192.168.1.112:19443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp",
            kindNoSsid.fullPairingUrl,
        )
        assertEquals(
            "https://192.168.1.112:19443",
            ParsedKirikaPairingFragment.parse(kindNoSsid.fullPairingUrl).hostOrigin,
        )
        assertEquals(
            "https://192.168.1.112:19443",
            ParsedKirikaPairingFragment.parse(noSsidUrl).hostOrigin,
        )

        // Percent-encoded spaces in SSID
        val spacedUrl = "$noSsidUrl&ssid=My%20Home%20WiFi%205G"
        val parsedSpaced = CompanionQRPayload.parse(spacedUrl)
        assertNotNull(parsedSpaced)
        assertEquals("My Home WiFi 5G", parsedSpaced!!.suggestedSsid)
        val kindSpaced = parsedSpaced.sourceKind as CompanionQRPayload.SourceKind.ShirabePairingLink
        val cryptoFragment = ParsedKirikaPairingFragment.parse(kindSpaced.fullPairingUrl)
        assertEquals("https://192.168.1.112:19443", cryptoFragment.hostOrigin)
        assertEquals("My Home WiFi 5G", cryptoFragment.suggestedSsid)

        // Percent-encoded CJK SSID + trailing slash + uppercase /PAIR/ + legacy shirabe-companion scheme
        val cjkUrl =
            "shirabe-companion://192.168.1.112:19443/PAIR/#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp&ssid=%E5%AE%B6%E5%BA%AD%20WiFi%2B5G"
        val parsedCjk = CompanionQRPayload.parse(cjkUrl)
        assertNotNull(parsedCjk)
        assertEquals("家庭 WiFi+5G", parsedCjk!!.suggestedSsid)
        val kindCjk = parsedCjk.sourceKind as CompanionQRPayload.SourceKind.ShirabePairingLink
        assertTrue(kindCjk.fullPairingUrl.startsWith("https://192.168.1.112:19443/pair#"))
        assertEquals("家庭 WiFi+5G", ParsedKirikaPairingFragment.parse(cjkUrl).suggestedSsid)

        // Control chars, whitespace-only, or >64 char SSIDs are safely ignored while keeping pairing valid
        val ctrlSsid = CompanionQRPayload.parse("$noSsidUrl&ssid=Bad%0ANet")
        assertNotNull(ctrlSsid)
        assertNull(ctrlSsid!!.suggestedSsid)

        val tooLongSsid = CompanionQRPayload.parse("$noSsidUrl&ssid=${"x".repeat(65)}")
        assertNotNull(tooLongSsid)
        assertNull(tooLongSsid!!.suggestedSsid)

        val blankSsid = CompanionQRPayload.parse("$noSsidUrl&ssid=%20%20")
        assertNotNull(blankSsid)
        assertNull(blankSsid!!.suggestedSsid)

        // remote-t3 with all-zero fp produces null gatewayCertFingerprint
        val zeroFp = "0".repeat(64)
        val t3Url =
            "shirabe-linker://192.168.1.112:19443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t3&fp=$zeroFp"
        val parsedT3 = CompanionQRPayload.parse(t3Url)
        assertNotNull(parsedT3)
        assertNull(parsedT3!!.gatewayCertFingerprint)
        assertEquals("remote-t3", (parsedT3.sourceKind as CompanionQRPayload.SourceKind.ShirabePairingLink).scope)
    }

    @Test
    fun parsesShirabeLinkerPairSchemeIpv6PreservingBrackets() {
        val cid = "a".repeat(32)
        val wid = "b".repeat(32)
        val code = "A".repeat(22)
        val fp = "e".repeat(64)
        val raw =
            "shirabe-linker://[fd00::1]:19443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp&ssid=Lab%20IPv6"

        val parsed = CompanionQRPayload.parse(raw)
        assertNotNull(parsed)
        assertEquals("fd00::1", parsed!!.hostAddress)
        assertEquals(19443, parsed.webUiPort)
        assertTrue(parsed.webUiUsesHttps)
        assertEquals(fp, parsed.gatewayCertFingerprint)
        assertEquals("Lab IPv6", parsed.suggestedSsid)
        val kind = parsed.sourceKind as CompanionQRPayload.SourceKind.ShirabePairingLink
        assertTrue(kind.fullPairingUrl.startsWith("https://[fd00::1]:19443/pair#"))

        val cryptoFromCanonical = ParsedKirikaPairingFragment.parse(kind.fullPairingUrl)
        assertEquals("https://[fd00::1]:19443", cryptoFromCanonical.hostOrigin)
        assertEquals("Lab IPv6", cryptoFromCanonical.suggestedSsid)

        val cryptoFromRaw = ParsedKirikaPairingFragment.parse(raw)
        assertEquals("https://[fd00::1]:19443", cryptoFromRaw.hostOrigin)
        assertEquals("Lab IPv6", cryptoFromRaw.suggestedSsid)
    }

    @Test
    fun parsesLegacyHttpsPairingLinkWithOptionalSsidAndRejectsMalformedPairUris() {
        val cid = "a".repeat(32)
        val wid = "b".repeat(32)
        val code = "A".repeat(22)
        val fp = "f".repeat(64)
        val raw =
            "https://192.168.1.50:9443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp&ssid=%E4%B8%BB%E5%8D%A7%205G"

        val parsed = CompanionQRPayload.parse(raw)
        assertNotNull(parsed)
        assertTrue(parsed!!.sourceKind is CompanionQRPayload.SourceKind.ShirabePairingLink)
        assertEquals("主卧 5G", parsed.suggestedSsid)
        assertEquals("主卧 5G", ParsedKirikaPairingFragment.parse(raw).suggestedSsid)

        // Malformed shirabe-linker /pair URLs must return null
        assertNull(CompanionQRPayload.parse("shirabe-linker://192.168.1.112:19443/pair#v=1&cid=short"))
        assertNull(CompanionQRPayload.parse("shirabe-linker://192.168.1.112:0/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp"))
        assertNull(CompanionQRPayload.parse("shirabe-linker://192.168.1.112:70000/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t2&fp=$fp"))
        assertNull(CompanionQRPayload.parse("shirabe-linker://192.168.1.112:19443/pair#v=1&cid=$cid&wid=$wid&code=$code&scope=remote-t3&fp=$fp"))
    }

    @Test
    fun parsesDedicatedShirabeLinkerAndLegacyBootstrapUris() {
        val fp = "ab".repeat(32)
        val raw = "shirabe-linker://v1?host=192.168.10.2&port=9443&proxy_port=7890&ssid=HomeWiFi&name=StudioMac&fp=$fp&token=secret123"
        val parsed = CompanionQRPayload.parse(raw)
        assertNotNull(parsed)
        assertEquals(CompanionQRPayload.SourceKind.CompanionBootstrap, parsed!!.sourceKind)
        assertEquals("192.168.10.2", parsed.hostAddress)
        assertEquals(9443, parsed.webUiPort)
        assertEquals(7890, parsed.httpProxyPort)
        assertEquals("HomeWiFi", parsed.suggestedSsid)
        assertEquals("StudioMac", parsed.suggestedName)
        assertEquals(fp, parsed.gatewayCertFingerprint)
        assertEquals("secret123", parsed.bearerToken)

        val legacy = CompanionQRPayload.parse("shirabe-companion://v1?host=mac.local&tls=false&port=9080")
        assertNotNull(legacy)
        assertEquals("mac.local", legacy!!.hostAddress)
        assertEquals(9080, legacy.webUiPort)
        assertFalse(legacy.webUiUsesHttps)
    }

    @Test
    fun parsesPlainHttpsAndHttpGatewayUrlsAndRejectsInvalid() {
        val plain = CompanionQRPayload.parse("https://192.168.1.50:9443")
        assertNotNull(plain)
        assertEquals(CompanionQRPayload.SourceKind.PlainGatewayUrl, plain!!.sourceKind)
        assertEquals("192.168.1.50", plain.hostAddress)
        assertEquals(9443, plain.webUiPort)
        assertTrue(plain.webUiUsesHttps)

        val defaultPort = CompanionQRPayload.parse("http://mac-studio.local")
        assertNotNull(defaultPort)
        assertEquals(80, defaultPort!!.webUiPort)
        assertFalse(defaultPort.webUiUsesHttps)

        assertNull(CompanionQRPayload.parse(""))
        assertNull(CompanionQRPayload.parse("not-a-url"))
        assertNull(CompanionQRPayload.parse("ftp://192.168.1.50"))
        assertNull(CompanionQRPayload.parse("shirabe-linker://v1?port=9443"))
    }

    @Test
    fun selfRegisterDtoDecodesStringAndNumericInt64AndComputesRefreshWindow() {
        val stringJson = """
        {
          "deviceId": "companion:cli_01",
          "observedPeerIp": "192.168.1.88",
          "observedPeerMac": "aa:bb:cc:dd:ee:ff",
          "registeredInDevices": true,
          "managedInDhcp": true,
          "updatedUnixSecs": "1797600123",
          "relayBootstrap": {
            "masqueAvailable": true,
            "http2RelayUrl": "https://192.168.1.50:9443/masque",
            "dohUrl": "https://192.168.1.50:9443/dns-query",
            "relayBearerToken": "tok_live_5m",
            "relayTokenExpiresUnixSecs": "1797600423",
            "httpProxyPort": 7890,
            "excludedDomains": ["local", "lan"]
          }
        }
        """.trimIndent()

        val decoded = json.decodeFromString<SelfRegisterCompanionDeviceResponseDto>(stringJson)
        val snap = decoded.toSnapshot()
        assertEquals("companion:cli_01", snap.deviceId)
        assertEquals("192.168.1.88", snap.observedPeerIp)
        assertEquals("aa:bb:cc:dd:ee:ff", snap.observedPeerMac)
        assertTrue(snap.registeredInDevices)
        assertTrue(snap.managedInDhcp)
        assertTrue(snap.masqueAvailable)
        assertEquals(1797600423L, snap.relayTokenExpiresUnixSecs)
        assertEquals(7890, decoded.relayBootstrap?.validHttpProxyPort)

        assertFalse(snap.needsRefresh(nowUnixSecs = 1797600362L))
        assertTrue(snap.needsRefresh(nowUnixSecs = 1797600363L))
        assertTrue(snap.needsRefresh(nowUnixSecs = 1797600500L))

        val numericJson = """
        {
          "deviceId": "companion:cli_02",
          "updatedUnixSecs": 1797600100,
          "relayBootstrap": {
            "masqueAvailable": false,
            "relayTokenExpiresUnixSecs": 0,
            "httpProxyPort": 0
          }
        }
        """.trimIndent()

        val decodedNum = json.decodeFromString<SelfRegisterCompanionDeviceResponseDto>(numericJson)
        val snapNum = decodedNum.toSnapshot()
        assertEquals(1797600100L, snapNum.updatedUnixSecs)
        assertNull(snapNum.relayTokenExpiresUnixSecs)
        assertNull(decodedNum.relayBootstrap?.validHttpProxyPort)
        assertFalse(snapNum.needsRefresh(nowUnixSecs = 1797600280L))
        assertTrue(snapNum.needsRefresh(nowUnixSecs = 1797600281L))
    }
}
