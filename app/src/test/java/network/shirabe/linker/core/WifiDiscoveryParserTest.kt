package network.shirabe.linker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiDiscoveryParserTest {

    @Test
    fun parsesCmdWifiStatusConnectedDisconnectedQuotedAndEscapedSsids() {
        val standardStatus = """
            Wifi is enabled
            Wifi is connected to "HomeWiFi-5G"
            WifiInfo: SSID: "HomeWiFi-5G", BSSID: aa:bb:cc:dd:ee:ff, MAC: 02:00:00:00:00:00, RSSI: -52, Link speed: 866Mbps
        """.trimIndent()
        assertEquals("HomeWiFi-5G", WifiShellOutputParser.parseWifiStatusSsid(standardStatus))
        assertEquals(-52, WifiShellOutputParser.parseWifiStatusRssi(standardStatus))

        val escapedQuotesStatus = """
            Wifi is enabled
            Wifi is connected to "Alice's \"Home\" \\ 5G"
        """.trimIndent()
        assertEquals("Alice's \"Home\" \\ 5G", WifiShellOutputParser.parseWifiStatusSsid(escapedQuotesStatus))

        val utf8HexStatus = """
            Wifi is enabled
            Wifi is connected to "\xe5\xae\xb6\xe5\xba\xad 5G"
        """.trimIndent()
        assertEquals("家庭 5G", WifiShellOutputParser.parseWifiStatusSsid(utf8HexStatus))

        // Fallback to WifiInfo line when summary line is absent (including commas inside quoted SSID)
        val wifiInfoOnly = """
            Wifi is enabled
            WifiInfo: SSID: "Home, Sweet, Net", BSSID: 11:22:33:44:55:66, RSSI: -61
        """.trimIndent()
        assertEquals("Home, Sweet, Net", WifiShellOutputParser.parseWifiStatusSsid(wifiInfoOnly))
        assertEquals(-61, WifiShellOutputParser.parseWifiStatusRssi(wifiInfoOnly))

        // Disconnected / disabled / hidden unknown SSID -> null
        assertNull(WifiShellOutputParser.parseWifiStatusSsid("Wifi is disabled"))
        assertNull(WifiShellOutputParser.parseWifiStatusSsid("Wifi is enabled\nWifi is not connected"))
        assertNull(WifiShellOutputParser.parseWifiStatusSsid("Wifi is connected to \"<unknown ssid>\""))
        assertNull(WifiShellOutputParser.parseWifiStatusSsid("WifiInfo: SSID: <unknown ssid>, BSSID: 00:00:00:00:00:00"))
    }

    @Test
    fun parsesCmdWifiListScanResultsDedupHiddenQuotedAndSignalSorted() {
        val scanOutput = """
                BSSID              Frequency      RSSI           Age(sec)     SSID                                 Flags
          aa:bb:cc:dd:ee:01          2437        -65             1.234       HomeWiFi-5G                          [WPA2-PSK-CCMP][ESS]
          aa:bb:cc:dd:ee:02          5180        -48             0.900       HomeWiFi-5G                          [WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]
          11:22:33:44:55:01          5745        -55             2.100       My Cafe Guest                        [WPA2-PSK-CCMP][ESS]
          11:22:33:44:55:02          2412        -40             3.500                                            [WPA2-PSK-CCMP][ESS]
          11:22:33:44:55:03          2412        -45             3.500       \x00\x00\x00\x00                     [WPA2-PSK-CCMP][ESS]
          11:22:33:44:55:04          5200        -80             4.000       "Quoted \"Net\""                     [WPA3-SAE][ESS]
          11:22:33:44:55:05          5220        -60             0.500       家庭 WiFi [5G]                       [WPA2-PSK-CCMP][ESS]
          11:22:33:44:55:06          5240        -42             1.100       Studio_Fiber                         [RSN-SAE-CCMP][ESS]
          11:22:33:44:55:07          5260        -70             1.100       <unknown ssid>                       [ESS]
        """.trimIndent()

        val parsed = WifiShellOutputParser.parseWifiScanResults(scanOutput)
        assertEquals(
            listOf(
                DiscoveredWifiNetwork(ssid = "Studio_Fiber", rssiDbm = -42, isConnected = false),
                DiscoveredWifiNetwork(ssid = "HomeWiFi-5G", rssiDbm = -48, isConnected = false),
                DiscoveredWifiNetwork(ssid = "My Cafe Guest", rssiDbm = -55, isConnected = false),
                DiscoveredWifiNetwork(ssid = "家庭 WiFi [5G]", rssiDbm = -60, isConnected = false),
                DiscoveredWifiNetwork(ssid = "Quoted \"Net\"", rssiDbm = -80, isConnected = false),
            ),
            parsed,
        )
    }

    @Test
    fun mergesConnectedWifiFirstAndDeduplicatesScannedNetworks() {
        val scanned = listOf(
            DiscoveredWifiNetwork(ssid = "NeighborStrong", rssiDbm = -38),
            DiscoveredWifiNetwork(ssid = "HomeWiFi-5G", rssiDbm = -58),
            DiscoveredWifiNetwork(ssid = "HomeWiFi-5G", rssiDbm = -50),
            DiscoveredWifiNetwork(ssid = "Office", rssiDbm = -64),
        )

        val merged = WifiShellOutputParser.mergeDiscoveredNetworks(
            connectedSsid = "HomeWiFi-5G",
            connectedRssi = -51,
            scanned = scanned,
        )
        assertEquals(3, merged.size)
        assertEquals("HomeWiFi-5G", merged[0].ssid)
        assertTrue(merged[0].isConnected)
        assertEquals(-51, merged[0].rssiDbm)

        assertEquals("NeighborStrong", merged[1].ssid)
        assertFalse(merged[1].isConnected)
        assertEquals(-38, merged[1].rssiDbm)

        assertEquals("Office", merged[2].ssid)
        assertFalse(merged[2].isConnected)

        // Connected hidden/unscanned Wi-Fi is still prepended first
        val mergedHiddenConnected = WifiShellOutputParser.mergeDiscoveredNetworks(
            connectedSsid = "HiddenHome",
            connectedRssi = -49,
            scanned = listOf(DiscoveredWifiNetwork(ssid = "Other", rssiDbm = -60)),
        )
        assertEquals(2, mergedHiddenConnected.size)
        assertEquals("HiddenHome", mergedHiddenConnected[0].ssid)
        assertTrue(mergedHiddenConnected[0].isConnected)
        assertEquals("Other", mergedHiddenConnected[1].ssid)
    }

    @Test
    fun shizukuWifiDiscoveryArgsMatchAllowListedReadOnlyCommands() {
        assertEquals(listOf("cmd", "wifi", "status"), ProxySpec.shizukuWifiStatusArgs())
        assertEquals(listOf("cmd", "wifi", "list-scan-results"), ProxySpec.shizukuWifiScanResultsArgs())
    }
}
