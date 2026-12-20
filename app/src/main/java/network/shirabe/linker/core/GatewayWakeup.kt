package network.shirabe.linker.core

/** The full TLS pin must be usable even though discovery only advertises its first 16 digits. */
fun normalizeGatewayPin(raw: String): String? =
    raw.replace(":", "").replace(" ", "").lowercase().takeIf {
        it.length == 64 && it.any { digit -> digit != '0' } && it.all { digit -> digit in '0'..'9' || digit in 'a'..'f' }
    }

/** Public hints only. In particular there is no address, port or authentication data here. */
data class GatewayWakeup(val fp: String, val boot: String, val generation: ULong, val ready: Boolean) {
    companion object {
        const val SERVICE_TYPE = "_shirabe-gw._tcp."
        private val fingerprint = Regex("[0-9a-f]{16}")
        private val bootId = Regex("[0-9a-f]{12}")

        fun parse(txt: Map<String, String>): GatewayWakeup? {
            if (txt["v"] != "1") return null
            val fp = txt["fp"]?.takeIf(fingerprint::matches) ?: return null
            val boot = txt["boot"]?.takeIf(bootId::matches) ?: return null
            val gen = txt["gen"]?.takeIf { it.all { c -> c in '0'..'9' } }?.toULongOrNull() ?: return null
            val ready = when (txt["ready"]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            return GatewayWakeup(fp, boot, gen, ready)
        }
    }
}

enum class WakeupAction { IGNORE, VERIFY, PAUSE }

/** Scoped to one paired gateway on one Wi-Fi link. Ignore goodbyes for unverified instances. */
class GatewayWakeupMatcher(pin: String) {
    private val prefix = normalizeGatewayPin(pin)?.take(16)
    val instanceName = prefix?.let { "shirabe-" + it.take(12) }
    private var last: GatewayWakeup? = null

    fun update(name: String, hint: GatewayWakeup, standby: Boolean, sseConnected: Boolean): WakeupAction {
        if (name != instanceName || hint.fp != prefix) return WakeupAction.IGNORE
        val previous = last
        last = hint
        return when {
            !hint.ready -> if (sseConnected) WakeupAction.IGNORE else WakeupAction.PAUSE
            standby && sseConnected -> WakeupAction.IGNORE // The open stream owns soft resume.
            standby || previous?.ready == false || (previous != null && previous != hint) -> WakeupAction.VERIFY
            else -> WakeupAction.IGNORE // First observation on an already authenticated link is a baseline.
        }
    }

    fun lost(name: String, sseConnected: Boolean): WakeupAction {
        if (name != instanceName || last == null) return WakeupAction.IGNORE
        last = null
        return if (sseConnected) WakeupAction.IGNORE else WakeupAction.PAUSE
    }
}
