package network.shirabe.linker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GatewayWakeupTest {
    private val raw = mapOf("v" to "1", "fp" to "0123456789abcdef", "boot" to "abcdef123456",
        "gen" to "18446744073709551615", "ready" to "1")
    private val ready = checkNotNull(GatewayWakeup.parse(raw))
    private val pin = "01:23:45:67 89:AB:CD:EF" + "0".repeat(48)
    private val matcher = GatewayWakeupMatcher(pin)
    private val name = "shirabe-0123456789ab"

    @Test
    fun strictlyParsesPublicTxtAndUnsignedGenerations() {
        assertEquals(ULong.MAX_VALUE, ready.generation)
        assertEquals(ready, GatewayWakeup.parse(raw + ("port" to "1") + ("host" to "untrusted")))
        val invalid = mapOf(
            "v" to listOf("2", "01"),
            "fp" to listOf("0123456789abcde", "0123456789ABCDEF", "0123456789abcdeg"),
            "boot" to listOf("abcdef12345", "abcdef1234567", "Abcdef123456"),
            "gen" to listOf("-1", "+1", "1.0", " 42", "18446744073709551616"),
            "ready" to listOf("true", "2", "00"),
        )
        for ((key, values) in invalid) {
            assertNull(GatewayWakeup.parse(raw - key))
            for (value in values + "") assertNull("$key=$value", GatewayWakeup.parse(raw + (key to value)))
        }
    }

    @Test
    fun onlyPairedPrefixAndExactInstanceCanAffectThisLink() {
        assertEquals(name, matcher.instanceName)
        for (bad in listOf("", "0".repeat(64), ready.fp, "x".repeat(64), pin + "0")) {
            assertNull(GatewayWakeupMatcher(bad).instanceName)
        }
        assertEquals(WakeupAction.IGNORE, matcher.update("other", ready, true, false))
        assertEquals(WakeupAction.IGNORE, matcher.update(name, ready.copy(fp = "0123456789ab0000"), true, false))
        assertEquals(WakeupAction.IGNORE, matcher.lost(name, false))
        assertEquals(WakeupAction.VERIFY, matcher.update(name, ready, true, false))
        assertEquals(WakeupAction.IGNORE, matcher.lost("other", false))
        assertEquals(WakeupAction.PAUSE, matcher.lost(name, false))
        assertEquals(WakeupAction.IGNORE, matcher.lost(name, false))
    }

    @Test
    fun handlesBootGenerationReadinessAndRediscoveryWithoutOverridingLiveSse() {
        val initial = ready.copy(generation = 1u)
        assertEquals(WakeupAction.IGNORE, matcher.update(name, initial, false, true))
        assertEquals(WakeupAction.IGNORE, matcher.update(name, initial, false, true))
        assertEquals(WakeupAction.VERIFY, matcher.update(name, ready, false, true))
        val rotated = ready.copy(boot = "111111111111")
        assertEquals(WakeupAction.VERIFY, matcher.update(name, rotated, false, false))
        assertEquals(WakeupAction.PAUSE, matcher.update(name, rotated.copy(ready = false), false, false))
        assertEquals(WakeupAction.VERIFY, matcher.update(name, rotated, false, false))
        assertEquals(WakeupAction.IGNORE, matcher.update(name, rotated.copy(ready = false), false, true))
        assertEquals(WakeupAction.IGNORE, matcher.update(name, rotated, true, true))
        assertEquals(WakeupAction.IGNORE, matcher.lost(name, true))
        assertEquals(WakeupAction.VERIFY, matcher.update(name, rotated, true, false))
    }
}
