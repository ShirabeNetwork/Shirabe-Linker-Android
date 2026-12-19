package network.shirabe.linker.core

import java.io.ByteArrayOutputStream

/** Single Wi-Fi network candidate presented in the Home Wi-Fi SSID picker. */
data class DiscoveredWifiNetwork(
    val ssid: String,
    val rssiDbm: Int? = null,
    val isConnected: Boolean = false,
)

enum class WifiDiscoverySource {
    SHIZUKU,
    WIFI_MANAGER,
    NONE,
}

data class WifiDiscoveryResult(
    val networks: List<DiscoveredWifiNetwork> = emptyList(),
    val connectedSsid: String? = null,
    val source: WifiDiscoverySource = WifiDiscoverySource.NONE,
    val needsLocationPermission: Boolean = false,
    val errorMessage: String? = null,
)

/** How a host's Home Wi-Fi SSID was determined after QR pairing / import. */
enum class HomeSsidResolutionSource {
    QR_SUGGESTED,
    EXISTING_PROFILE,
    ACTIVE_CONNECTED_WIFI,
    NEEDS_MANUAL_PICKER,
}

/** Deterministic output of [HomeWifiSsidResolver.resolveAfterPairing]. */
data class HomeSsidResolution(
    val resolvedSsids: List<String>,
    val autoSelectedSsid: String?,
    val source: HomeSsidResolutionSource,
    val shouldShowPicker: Boolean,
)

/**
 * Pure, testable Home Wi-Fi SSID resolver for Same-LAN pairing auto-detection.
 *
 * When a pairing QR omits `&ssid=`, Shirabe Linker assumes the Android device is on the
 * same LAN Wi-Fi as the Mac Gateway and immediately selects the phone's currently connected
 * active Wi-Fi SSID (never an arbitrary nearby scan result!). Only requests the manual
 * Wi-Fi picker dialog when the active connected SSID cannot be determined.
 */
object HomeWifiSsidResolver {
    fun resolveAfterPairing(
        qrSuggestedSsid: String?,
        existingTargetSsids: List<String>,
        activeConnectedSsid: String?,
        scannedNetworks: List<DiscoveredWifiNetwork> = emptyList(),
    ): HomeSsidResolution {
        val cleanExisting = LinkedHashSet<String>().apply {
            for (raw in existingTargetSsids) {
                WifiShellOutputParser.sanitizeScannedSsid(raw)?.let { add(it) }
            }
        }

        val cleanQr = WifiShellOutputParser.sanitizeScannedSsid(qrSuggestedSsid)
        if (cleanQr != null) {
            cleanExisting.add(cleanQr)
            return HomeSsidResolution(
                resolvedSsids = cleanExisting.toList(),
                autoSelectedSsid = cleanQr,
                source = HomeSsidResolutionSource.QR_SUGGESTED,
                shouldShowPicker = false,
            )
        }

        if (cleanExisting.isNotEmpty()) {
            return HomeSsidResolution(
                resolvedSsids = cleanExisting.toList(),
                autoSelectedSsid = null,
                source = HomeSsidResolutionSource.EXISTING_PROFILE,
                shouldShowPicker = false,
            )
        }

        // Same-LAN auto-detection: strictly prefer the currently connected active Wi-Fi SSID,
        // NEVER picking an arbitrary nearby scan result with isConnected == false.
        val cleanActive = WifiShellOutputParser.sanitizeScannedSsid(activeConnectedSsid)
            ?: scannedNetworks
                .firstOrNull { it.isConnected }
                ?.let { WifiShellOutputParser.sanitizeScannedSsid(it.ssid) }

        if (cleanActive != null) {
            return HomeSsidResolution(
                resolvedSsids = listOf(cleanActive),
                autoSelectedSsid = cleanActive,
                source = HomeSsidResolutionSource.ACTIVE_CONNECTED_WIFI,
                shouldShowPicker = false,
            )
        }

        return HomeSsidResolution(
            resolvedSsids = emptyList(),
            autoSelectedSsid = null,
            source = HomeSsidResolutionSource.NEEDS_MANUAL_PICKER,
            shouldShowPicker = true,
        )
    }
}

/**
 * Pure, testable parser for Android `cmd wifi status` and `cmd wifi list-scan-results`
 * shell outputs (used by Path A Shizuku discovery with zero Location permission) plus
 * shared deduplication/sorting logic reused by Path B (`WifiManager`).
 */
object WifiShellOutputParser {
    private val SCAN_ROW_REGEX = Regex(
        """^\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\s+(\d+)\s+(-?\d+)\s+(\d+(?:\.\d+)?)\s+(.*)$""",
    )
    private val ONLY_FLAGS_REGEX = Regex("""^(?:\[[^\]]+\])+$""")
    private val TRAILING_MULTISPACE_FLAGS_REGEX = Regex("""\s{2,}(?:\[[^\]]+\])+$""")
    private val TRAILING_KNOWN_FLAGS_REGEX = Regex(
        """\s+(?:\[(?:ESS|IBSS|WPA\d*|RSN|WPS|WEP|OWE|SAE|EAP|PSK|WAPI|UTF-8|MFPC|MFPR|NONE|BLE|P2P)[^\]]*\](?:\[[^\]]+\])*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val RSSI_REGEX = Regex("""\bRSSI:\s*(-?\d+)\b""")

    /**
     * Extracts the currently connected Wi-Fi SSID from `cmd wifi status` output,
     * returning `null` when Wi-Fi is disabled, disconnected, or hidden (`<unknown ssid>`).
     */
    fun parseWifiStatusSsid(output: String): String? {
        if (output.isBlank()) return null

        val lines = output.lineSequence().map { it.trim() }.toList()
        val connectedMarker = "Wifi is connected to "
        for (line in lines) {
            val idx = line.indexOf(connectedMarker, ignoreCase = true)
            if (idx >= 0) {
                val raw = line.substring(idx + connectedMarker.length).trim()
                decodeEscapedSsid(raw)?.let { return it }
            }
        }

        // Fallback: parse `WifiInfo: SSID: "...", BSSID: ...` if the summary line is absent.
        for (line in lines) {
            val ssidIdx = findStandaloneSsidFieldIndex(line)
            if (ssidIdx >= 0) {
                val after = line.substring(ssidIdx).trimStart()
                val raw = extractSsidFieldToken(after)
                decodeEscapedSsid(raw)?.let { return it }
            }
        }

        return null
    }

    /** Extracts the live connected RSSI in dBm from `cmd wifi status` if present. */
    fun parseWifiStatusRssi(output: String): Int? {
        val match = RSSI_REGEX.find(output) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it in -127..-1 }
    }

    /**
     * Parses `cmd wifi list-scan-results` table rows into deduplicated visible networks,
     * keeping the strongest RSSI per SSID and sorting strongest signal first.
     */
    fun parseWifiScanResults(output: String): List<DiscoveredWifiNetwork> {
        if (output.isBlank()) return emptyList()

        val strongestBySsid = LinkedHashMap<String, Int?>()
        for (line in output.lineSequence()) {
            val match = SCAN_ROW_REGEX.matchEntire(line) ?: continue
            val rssi = match.groupValues[3].toIntOrNull()?.takeIf { it in -127..0 }
            val remainder = match.groupValues[5].trim()
            if (remainder.isEmpty() || ONLY_FLAGS_REGEX.matches(remainder)) {
                continue
            }

            val rawSsid = stripTrailingScanFlags(remainder)
            val cleanSsid = decodeEscapedSsid(rawSsid) ?: continue
            val existing = strongestBySsid[cleanSsid]
            if (!strongestBySsid.containsKey(cleanSsid) ||
                (rssi != null && (existing == null || rssi > existing))
            ) {
                strongestBySsid[cleanSsid] = rssi
            }
        }

        return strongestBySsid.entries
            .map { (ssid, rssi) -> DiscoveredWifiNetwork(ssid = ssid, rssiDbm = rssi, isConnected = false) }
            .sortedWith(
                compareByDescending<DiscoveredWifiNetwork> { it.rssiDbm ?: Int.MIN_VALUE }
                    .thenBy { it.ssid.lowercase() },
            )
    }

    /**
     * Merges the currently connected Wi-Fi (highlighted first) with nearby scanned SSIDs,
     * deduplicating by SSID and preserving strongest RSSI ordering for non-connected entries.
     */
    fun mergeDiscoveredNetworks(
        connectedSsid: String?,
        connectedRssi: Int? = null,
        scanned: List<DiscoveredWifiNetwork>,
    ): List<DiscoveredWifiNetwork> {
        val cleanConnected = connectedSsid?.let { sanitizeScannedSsid(it) }
        val strongestBySsid = LinkedHashMap<String, Int?>()

        for (item in scanned) {
            val clean = sanitizeScannedSsid(item.ssid) ?: continue
            val existing = strongestBySsid[clean]
            if (!strongestBySsid.containsKey(clean) ||
                (item.rssiDbm != null && (existing == null || item.rssiDbm > existing))
            ) {
                strongestBySsid[clean] = item.rssiDbm
            }
        }

        val out = ArrayList<DiscoveredWifiNetwork>(strongestBySsid.size + 1)
        if (cleanConnected != null) {
            val scannedRssi = strongestBySsid.remove(cleanConnected)
            out.add(
                DiscoveredWifiNetwork(
                    ssid = cleanConnected,
                    rssiDbm = connectedRssi ?: scannedRssi,
                    isConnected = true,
                ),
            )
        }

        val others = strongestBySsid.entries
            .map { (ssid, rssi) -> DiscoveredWifiNetwork(ssid = ssid, rssiDbm = rssi, isConnected = false) }
            .sortedWith(
                compareByDescending<DiscoveredWifiNetwork> { it.rssiDbm ?: Int.MIN_VALUE }
                    .thenBy { it.ssid.lowercase() },
            )
        out.addAll(others)
        return out
    }

    /**
     * Unquotes and unescapes an SSID token emitted by Android `cmd wifi` / `wpa_supplicant`
     * (supporting `\"`, `\\`, and `\xHH` UTF-8 hex escapes) and rejects hidden/invalid values.
     */
    fun decodeEscapedSsid(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val inner = if (trimmed.length >= 2 && trimmed.startsWith('"') && trimmed.endsWith('"')) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        if (inner.isEmpty()) return null

        val decoded = unescapeShellSsid(inner)
        return sanitizeScannedSsid(decoded)
    }

    /** Validates an already-decoded SSID (e.g. from `ScanResult.wifiSsid.bytes` or `WifiInfo`). */
    fun sanitizeScannedSsid(raw: String?): String? {
        val clean = raw?.trim() ?: return null
        if (clean.isEmpty() || clean.length > 64) return null
        if (clean.equals("<unknown ssid>", ignoreCase = true)) return null
        if (clean.any { Character.isISOControl(it) }) return null
        return clean
    }

    private fun stripTrailingScanFlags(remainder: String): String {
        val strippedMulti = TRAILING_MULTISPACE_FLAGS_REGEX.replace(remainder, "")
        if (strippedMulti != remainder) {
            return strippedMulti.trim()
        }
        val strippedKnown = TRAILING_KNOWN_FLAGS_REGEX.replace(remainder, "")
        return strippedKnown.trim()
    }

    private fun findStandaloneSsidFieldIndex(line: String): Int {
        var searchFrom = 0
        while (searchFrom < line.length) {
            val idx = line.indexOf("SSID:", startIndex = searchFrom, ignoreCase = false)
            if (idx < 0) return -1
            val prevIsLetter = idx > 0 && line[idx - 1].isLetter()
            if (!prevIsLetter) {
                return idx + "SSID:".length
            }
            searchFrom = idx + "SSID:".length
        }
        return -1
    }

    private fun extractSsidFieldToken(afterSsidColon: String): String {
        if (afterSsidColon.isEmpty()) return ""
        if (afterSsidColon.startsWith('"')) {
            var i = 1
            while (i < afterSsidColon.length) {
                val ch = afterSsidColon[i]
                if (ch == '\\' && i + 1 < afterSsidColon.length) {
                    i += 2
                    continue
                }
                if (ch == '"') {
                    return afterSsidColon.substring(0, i + 1)
                }
                i += 1
            }
            return afterSsidColon
        }
        val commaIdx = afterSsidColon.indexOf(',')
        return if (commaIdx >= 0) afterSsidColon.substring(0, commaIdx) else afterSsidColon
    }

    private fun unescapeShellSsid(input: String): String {
        if (!input.contains('\\')) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '\\' && i + 1 < input.length) {
                when (val next = input[i + 1]) {
                    '"' -> {
                        out.write('"'.code)
                        i += 2
                        continue
                    }
                    '\\' -> {
                        out.write('\\'.code)
                        i += 2
                        continue
                    }
                    'x', 'X' -> {
                        if (i + 3 < input.length) {
                            val hi = Character.digit(input[i + 2], 16)
                            val lo = Character.digit(input[i + 3], 16)
                            if (hi >= 0 && lo >= 0) {
                                out.write((hi shl 4) or lo)
                                i += 4
                                continue
                            }
                        }
                    }
                }
            }
            out.write(ch.toString().toByteArray(Charsets.UTF_8))
            i += 1
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
