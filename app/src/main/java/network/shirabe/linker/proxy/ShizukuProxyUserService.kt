package network.shirabe.linker.proxy

import androidx.annotation.Keep
import network.shirabe.linker.core.ProxySpec
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Privileged Shizuku UserService running inside Shizuku's `shell` (UID 2000) or `root` process.
 *
 * Security invariant: strictly allow-lists `settings`, `pm grant`, and read-only `cmd wifi`
 * commands using argv arrays via [ProcessBuilder] (never `sh -c`) and rejects malformed inputs.
 */
@Keep
class ShizukuProxyUserService : IShizukuProxyService.Stub() {
    override fun destroy() {
        exitProcess(0)
    }

    override fun applyGlobalProxy(hostPort: String?, exclusionCsv: String?): String {
        val target = hostPort?.trim().orEmpty()
        if (target.isEmpty() || !SAFE_HOST_PORT_REGEX.matches(target)) {
            return "ERR:invalid host:port"
        }
        val exclusion = exclusionCsv?.trim().orEmpty()
        if (exclusion.isNotEmpty() && !SAFE_CSV_REGEX.matches(exclusion)) {
            return "ERR:invalid exclusion list"
        }

        val proxyResult = runCommand(listOf("settings", "put", "global", "http_proxy", target))
        if (proxyResult != "OK") return proxyResult

        if (exclusion.isNotEmpty()) {
            runCommand(listOf("settings", "put", "global", "global_http_proxy_exclusion_list", exclusion))
        }
        return "OK"
    }

    override fun clearGlobalProxy(): String {
        val clearResult = runCommand(ProxySpec.shizukuClearProxyArgs())
        runCommand(ProxySpec.shizukuClearExclusionArgs())
        return clearResult
    }

    override fun grantWriteSecureSettings(packageName: String?): String {
        val pkg = packageName?.trim().orEmpty()
        if (pkg != ProxySpec.PACKAGE_NAME) {
            return "ERR:disallowed package"
        }
        return runCommand(ProxySpec.shizukuSelfGrantArgs(pkg))
    }

    override fun readWifiStatus(): String =
        runCommandWithOutput(ProxySpec.shizukuWifiStatusArgs())

    override fun listWifiScanResults(): String =
        runCommandWithOutput(ProxySpec.shizukuWifiScanResultsArgs())

    private fun runCommand(argv: List<String>): String {
        return try {
            val proc = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .start()
            val output = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText().trim() }
            val code = proc.waitFor()
            if (code == 0) {
                "OK"
            } else {
                "ERR:$code:${output.take(240)}"
            }
        } catch (e: Exception) {
            "ERR:exec:${e.message?.take(240) ?: "unknown"}"
        }
    }

    private fun runCommandWithOutput(argv: List<String>): String {
        return try {
            val proc = ProcessBuilder(argv)
                .redirectErrorStream(true)
                .start()
            val output = BufferedReader(InputStreamReader(proc.inputStream)).use {
                it.readText().take(MAX_IPC_OUTPUT_CHARS)
            }
            val code = proc.waitFor()
            if (code == 0) {
                "OK\n$output"
            } else {
                "ERR:$code:${output.trim().take(240)}"
            }
        } catch (e: Exception) {
            "ERR:exec:${e.message?.take(240) ?: "unknown"}"
        }
    }

    companion object {
        private const val MAX_IPC_OUTPUT_CHARS = 65_536
        private val SAFE_HOST_PORT_REGEX = Regex("^[A-Za-z0-9.:\\[\\]-]+:[0-9]{1,5}$")
        private val SAFE_CSV_REGEX = Regex("^[A-Za-z0-9.,*:/_-]+$")
    }
}
