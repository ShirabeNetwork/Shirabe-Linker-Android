package network.shirabe.linker.core

/**
 * Pure, testable Android Global HTTP Proxy specification and shell/settings command planner.
 *
 * Uses `Settings.Global.HTTP_PROXY` (`<host>:<port>` when active, `:0` when cleared) so
 * Android's single `VpnService` slot is NEVER occupied.
 */
data class ProxySpec(
    val host: String,
    val port: Int,
    val excludedDomains: List<String> = DEFAULT_EXCLUDED_LAN_DOMAINS,
) {
    /** Formatted value written to `Settings.Global.HTTP_PROXY`. */
    val globalHttpProxyValue: String
        get() {
            val formattedHost = if (host.contains(":") && !host.startsWith("[")) "[$host]" else host
            return "$formattedHost:$port"
        }

    /** Comma-separated exclusion list written to `global_http_proxy_exclusion_list`. */
    val exclusionListCsv: String
        get() = buildExclusionCsv(excludedDomains)

    companion object {
        const val CLEAR_PROXY_VALUE: String = ":0"
        const val PACKAGE_NAME: String = "network.shirabe.linker"
        const val PERMISSION_WRITE_SECURE_SETTINGS: String = "android.permission.WRITE_SECURE_SETTINGS"

        /** One-line ADB command shown in the guided setup card and copied with 1 tap. */
        const val ADB_GRANT_COMMAND: String =
            "adb shell pm grant $PACKAGE_NAME $PERMISSION_WRITE_SECURE_SETTINGS"

        /** Emergency one-line ADB command to reset global proxy manually if ever needed. */
        const val ADB_CLEAR_PROXY_COMMAND: String =
            "adb shell settings put global http_proxy :0"

        private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9.:\\[\\]-]+$")
        private val SAFE_EXCLUSION_REGEX = Regex("^[A-Za-z0-9.*:/_-]+$")

        fun fromProfile(profile: GatewayHostProfile): Result<ProxySpec> {
            val host = profile.sanitizedHost
            if (host.isEmpty()) {
                return Result.failure(IllegalArgumentException("Mac Gateway host address is empty."))
            }
            if (!isSafeHost(host)) {
                return Result.failure(IllegalArgumentException("Host address contains disallowed characters: $host"))
            }
            if (profile.httpProxyPort !in 1..65535) {
                return Result.failure(IllegalArgumentException("HTTP proxy port must be between 1 and 65535."))
            }
            return Result.success(
                ProxySpec(
                    host = host,
                    port = profile.httpProxyPort,
                    excludedDomains = profile.excludedDomains,
                )
            )
        }

        fun isSafeHost(host: String): Boolean =
            host.isNotEmpty() && host.length <= 253 && SAFE_HOST_REGEX.matches(host)

        fun buildExclusionCsv(excludedDomains: List<String>): String {
            val entries = LinkedHashSet<String>()
            // Always keep loopback and RFC1918 local addresses direct.
            entries.add("localhost")
            entries.add("127.0.0.1")
            entries.add("::1")
            for (raw in excludedDomains) {
                val clean = raw.trim().trimStart('.').lowercase()
                if (clean.isNotEmpty() && SAFE_EXCLUSION_REGEX.matches(clean)) {
                    entries.add(clean)
                    if (!clean.startsWith("*") && clean.contains(".") && !clean.all { it.isDigit() || it == '.' }) {
                        entries.add(".$clean")
                    }
                }
            }
            return entries.joinToString(",")
        }

        /** Returns argv for setting `http_proxy` via Shizuku privileged `shell` process. */
        fun shizukuApplyProxyArgs(spec: ProxySpec): List<String> =
            listOf("settings", "put", "global", "http_proxy", spec.globalHttpProxyValue)

        /** Returns argv for setting `global_http_proxy_exclusion_list` via Shizuku. */
        fun shizukuExclusionArgs(spec: ProxySpec): List<String> =
            listOf("settings", "put", "global", "global_http_proxy_exclusion_list", spec.exclusionListCsv)

        /** Returns argv for clearing `http_proxy` back to `:0` via Shizuku. */
        fun shizukuClearProxyArgs(): List<String> =
            listOf("settings", "put", "global", "http_proxy", CLEAR_PROXY_VALUE)

        /** Returns argv for clearing `global_http_proxy_exclusion_list` via Shizuku. */
        fun shizukuClearExclusionArgs(): List<String> =
            listOf("settings", "delete", "global", "global_http_proxy_exclusion_list")

        /** Returns argv for self-granting `WRITE_SECURE_SETTINGS` via Shizuku so future switches are zero-IPC. */
        fun shizukuSelfGrantArgs(packageName: String = PACKAGE_NAME): List<String> =
            listOf("pm", "grant", packageName, PERMISSION_WRITE_SECURE_SETTINGS)

        /** Returns read-only argv for querying active Wi-Fi status via Shizuku without Location permission. */
        fun shizukuWifiStatusArgs(): List<String> =
            listOf("cmd", "wifi", "status")

        /** Returns read-only argv for listing nearby visible Wi-Fi scan results via Shizuku without Location permission. */
        fun shizukuWifiScanResultsArgs(): List<String> =
            listOf("cmd", "wifi", "list-scan-results")

        /** Interprets a raw `Settings.Global.HTTP_PROXY` read-back string as active or cleared. */
        fun isProxyActiveValue(raw: String?): Boolean {
            val clean = raw?.trim().orEmpty()
            return clean.isNotEmpty() && clean != CLEAR_PROXY_VALUE && clean != "null"
        }
    }
}

/**
 * Generates self-healing PAC script (`PROXY <mac>:<port>; DIRECT`) for optional manual copy,
 * matching iOS `PacProfileGenerator`.
 */
object PacScriptGenerator {
    fun generatePacScript(
        hostAddress: String,
        httpProxyPort: Int,
        excludedDomains: List<String> = DEFAULT_EXCLUDED_LAN_DOMAINS,
    ): String {
        val safeHost = sanitize(hostAddress)
        val domainChecks = excludedDomains
            .map { it.trim().trim('.').lowercase() }
            .filter { it.isNotEmpty() }
            .joinToString("\n") { domain ->
                val safe = sanitize(domain)
                "    if (dnsDomainIs(host, \"$safe\") || host === \"$safe\") return \"DIRECT\";"
            }

        return buildString {
            appendLine("// Generated by Shirabe Linker — self-healing LAN proxy with automatic DIRECT fallback")
            appendLine("function FindProxyForURL(url, host) {")
            appendLine("    if (isPlainHostName(host)) return \"DIRECT\";")
            appendLine("    if (host === \"localhost\" || host === \"127.0.0.1\" || host === \"::1\") return \"DIRECT\";")
            if (domainChecks.isNotEmpty()) {
                appendLine(domainChecks)
            }
            appendLine("    if (")
            appendLine("        isInNet(host, \"10.0.0.0\", \"255.0.0.0\") ||")
            appendLine("        isInNet(host, \"172.16.0.0\", \"255.240.0.0\") ||")
            appendLine("        isInNet(host, \"192.168.0.0\", \"255.255.0.0\") ||")
            appendLine("        isInNet(host, \"169.254.0.0\", \"255.255.0.0\") ||")
            appendLine("        isInNet(host, \"100.64.0.0\", \"255.192.0.0\")")
            appendLine("    ) {")
            appendLine("        return \"DIRECT\";")
            appendLine("    }")
            appendLine("    return \"PROXY $safeHost:$httpProxyPort; DIRECT\";")
            append("}")
        }
    }

    private fun sanitize(raw: String): String =
        raw.trim().replace("\\", "").replace("\"", "").replace("\n", "").replace("\r", "")
}
